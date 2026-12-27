package com.chavaillaz.jakarta.persistence.rsql;

import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.temporal.ChronoField.NANO_OF_SECOND;
import static org.apache.commons.lang3.ClassUtils.primitiveToWrapper;
import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.apache.commons.lang3.StringUtils.length;
import static org.apache.commons.lang3.StringUtils.stripEnd;
import static org.apache.commons.lang3.exception.ExceptionUtils.getThrowableList;
import static org.hibernate.type.SqlTypes.isCharacterType;

import jakarta.persistence.criteria.CommonAbstractCriteria;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.From;
import jakarta.persistence.criteria.ParameterExpression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.metamodel.Attribute;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.temporal.Temporal;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import cz.jirutka.rsql.parser.ast.ComparisonNode;
import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import org.hibernate.dialect.AbstractTransactSQLDialect;
import org.hibernate.dialect.CockroachDialect;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.dialect.OracleDialect;
import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.dialect.SQLServerDialect;
import org.hibernate.metamodel.mapping.JdbcMapping;
import org.hibernate.query.criteria.HibernateCriteriaBuilder;
import org.hibernate.query.sqm.NodeBuilder;
import org.hibernate.query.sqm.tree.domain.SqmPath;
import org.hibernate.query.sqm.tree.predicate.SqmComparisonPredicate;
import org.hibernate.type.ConvertedBasicType;
import org.hibernate.type.descriptor.converter.spi.BasicValueConverter;
import org.jspecify.annotations.Nullable;

/**
 * A single comparison of an RSQL query being translated, such as the {@code strength=gt=5} of
 * {@code origin==Ethiopia;strength=gt=5}, handed over to the {@link ComparisonPredicate} of its operator with
 * everything the predicate is built from: the path of the compared property, its type, and the arguments read as
 * that type.
 * <p>
 * The property is navigated and the arguments are read on demand, so that an operator comparing something else,
 * such as the size of a collection or an argument of its own type, is free to do so; the arguments of a
 * comparison a query applies more than once are read once per application.
 * <p>
 * This is handed over, never built: a comparison is created by the translation for each application of the
 * criteria, and belongs to that application alone.
 *
 * @see RsqlDialect#withOperator(ComparisonOperator, ComparisonPredicate)
 */
public final class RsqlComparison {

    /**
     * The largest number of wildcards, {@code *} or {@code %}, the argument of a comparison matching a string as a
     * pattern may hold, not counting those ending it. A database may evaluate a {@code like} by trying every
     * position of the value each wildcard may stand for, so that each wildcard followed by more of the pattern
     * multiplies the work by up to the length of the value: the few bytes of {@code *e*e*e*e*x} would otherwise
     * take H2 some 24 seconds to match against a single string of 255 e.
     *
     * @see #pattern(String)
     */
    public static final int MAX_WILDCARDS = 3;

    /**
     * The wildcards of a {@code like} pattern, the {@code *} of the RSQL convention and the {@code %} of SQL,
     * which the databases treat alike.
     */
    static final String WILDCARDS = "*%";

    /**
     * The number of characters of an argument or a selector an error message quotes, enough to recognize a filter
     * without writing the quarter of a megabyte a consumer is free to send into the logs of the application.
     */
    static final int MAX_QUOTED_LENGTH = 100;

    /**
     * The number of characters a message repeating what a consumer sent may hold, that of the parser or of the cause of a
     * refusal, and the number of those of a selector, which nearly every refusal of a comparison names as a whole.
     */
    static final int MAX_MESSAGE_LENGTH = 500;

    /**
     * The databases whose driver rounds a date and time to the digits of a second they hold, any other one comparing every
     * digit it is sent or cutting those it does not hold.
     */
    private static final List<Class<? extends Dialect>> ROUNDING = List.of(
            CockroachDialect.class, MySQLDialect.class, PostgreSQLDialect.class, SQLServerDialect.class);

    private final ComparisonNode node;

    private final PropertyPath property;

    private final RsqlDialect dialect;

    private final CriteriaBuilder criteriaBuilder;

    private final CommonAbstractCriteria query;

    private final From<?, ?> from;

    private @Nullable Path<?> parent;

    private @Nullable Path<?> path;

    /**
     * Creates the comparison handed over to the predicate of its operator.
     *
     * @param node            The comparison node, its selector being the one the API consumer sent
     * @param property        The selector resolved against the searchable properties and the metamodel
     * @param dialect         The dialect the query is translated with
     * @param criteriaBuilder The builder the predicate is created with
     * @param query           The query or subquery the predicate belongs to
     * @param from            The root or join the property is navigated from
     */
    RsqlComparison(ComparisonNode node, PropertyPath property, RsqlDialect dialect, CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, From<?, ?> from) {
        this.node = node;
        this.property = property;
        this.dialect = dialect;
        this.criteriaBuilder = criteriaBuilder;
        this.query = query;
        this.from = from;
    }

    /**
     * Gets the operator of the comparison, whose {@link ComparisonPredicate} is building its predicate.
     *
     * @return The operator of the comparison
     */
    public ComparisonOperator operator() {
        return node.getOperator();
    }

    /**
     * Gets the selector of the comparison as the API consumer sent it, which the error messages name rather than
     * the entity attribute path it resolves to, the searchable properties of a repository decoupling the two.
     *
     * @return The selector of the comparison
     */
    public String selector() {
        return node.getSelector();
    }

    /**
     * Gets the arguments of the comparison as the API consumer sent them, {@link #values()} reading them as the
     * type of the compared property.
     *
     * @return The arguments of the comparison, at least one unless its operator takes none
     */
    public List<String> arguments() {
        return node.getArguments();
    }

    /**
     * Gets the builder the predicate of the comparison is created with.
     *
     * @return The builder of the query
     */
    public CriteriaBuilder criteriaBuilder() {
        return criteriaBuilder;
    }

    /**
     * Gets the query the predicate belongs to, to create a subquery of a comparison from. This is the correlated
     * subquery of the comparison itself when it reaches through an association or a collection, see
     * {@link RsqlFilter}.
     *
     * @return The query or subquery the predicate belongs to
     */
    public CommonAbstractCriteria query() {
        return query;
    }

    /**
     * Gets the Java type of the compared values, the element type when a collection is compared, as the metamodel
     * reports it, or as the entity sets it for an attribute a generic superclass declares, a primitive being reported as
     * its wrapper so that a value read for it fits. A {@link java.util.Date} is one whatever type Hibernate binds it as.
     *
     * @return The Java type of the compared values
     */
    public Class<?> type() {
        return primitiveToWrapper(property.javaType());
    }

    /**
     * Gets the path of the compared property, its type being inferred from the call site as
     * {@link Path#get(String)} infers it, the path having been resolved against the metamodel beforehand.
     * <p>
     * An association or a collection the property is reached through is joined, and so is the compared property
     * itself when it is a collection, its elements being compared one by one within the correlated subquery of the
     * comparison. An association is left joined, the property being null for an entity not having it: an {@code is null}
     * or a negated subquery matches that entity, unless a collection behind the association has to hold an element.
     *
     * @param <T> The type of the compared values, inferred from the call site
     * @return The path of the compared property
     * @throws IllegalArgumentException if the compared property is a collection of entities or embeddables, which
     *                                  no argument compares to
     */
    @SuppressWarnings("unchecked")
    public <T> Path<T> path() {
        if (property.plural() && property.managed()) {
            // Only the attributes of such an element compare to an argument, as in notes.flavour, even to null
            throw new IllegalArgumentException("Cannot filter on collection property " + selector());
        }
        if (path == null) {
            path = property.navigate(parent());
        }
        return (Path<T>) path;
    }

    /**
     * Gets the path of the compared property as an ordered expression, for a comparison ordering it. The database
     * orders what the column holds, which is not the order of the constants of an enumeration when it holds their names.
     *
     * @param <Y> The type of the compared values, inferred from the call site
     * @return The path of the compared property
     * @throws IllegalArgumentException if the compared property is of a type nothing orders, or is an association or
     *                                  an embeddable of several attributes, even of a class ordering its instances, or a
     *                                  collection of them
     */
    @SuppressWarnings("unchecked")
    public <Y extends Comparable<? super Y>> Path<Y> orderedPath() {
        // Navigated first, so that a collection is refused as one whatever the operator compares it with
        Path<?> ordered = path();
        if (!property.ordered() || !Comparable.class.isAssignableFrom(type())) {
            throw unsupported();
        }
        return (Path<Y>) ordered;
    }

    /**
     * Refuses to compare the property to a value when its column holds a large object, such as the text of a {@code @Lob}
     * string: PostgreSQL would compare the number of the object rather than its text, keeping another object for each
     * argument, and Oracle would fail the statement.
     *
     * @throws IllegalArgumentException if the column of the compared property holds a large object
     */
    void requireNoLargeObject() {
        JdbcMapping mapping = mapping();
        if (mapping != null && mapping.getJdbcType().isLob()) {
            throw unsupported();
        }
    }

    /**
     * Gets the path the compared property is read or joined from, which is the root or join of the query for a
     * property of the entity itself, so that an operator comparing something else than the property, such as the
     * size of a collection, can navigate it itself.
     *
     * @return The path of the owner of the compared property
     */
    public Path<?> parent() {
        if (parent == null) {
            parent = property.parent(from);
        }
        return parent;
    }

    /**
     * Gets the compared attribute as the metamodel describes it, the collection itself when its elements are
     * compared.
     *
     * @return The compared attribute
     */
    public Attribute<?, ?> attribute() {
        return property.attribute();
    }

    /**
     * Reads the only argument of the comparison as the type of the compared property, for an operator taking one,
     * which is every operator but those of an {@link cz.jirutka.rsql.parser.ast.Arity arity} of zero. A time is cut to
     * the digits of a second it is bound with, so that the last nanosecond of a day is not rounded to midnight.
     *
     * @return The corresponding value, or {@code null} when the argument is the {@code null} literal
     * @throws IllegalArgumentException if the argument is no valid value of that type, or one the mapping of the
     *                                  property cannot hold, or if the operator of the comparison carries none
     * @see #parse(String, Class)
     */
    public @Nullable Object value() {
        List<String> arguments = arguments();
        if (arguments.isEmpty()) {
            // The predicate of an operator declared to take no argument asked for one, which only the dialect
            // registering the two can tell apart, the parser having accepted the comparison as written
            throw new IllegalArgumentException("Cannot filter on property %s with %s, which carries no argument".formatted(selector(), operator()));
        }
        return read(arguments.get(0));
    }

    /**
     * Reads every argument of the comparison as the type of the compared property, for an operator taking a list
     * of them, such as {@code =in=}, cutting a time as {@link #value()} does.
     *
     * @return The corresponding values, in order, a {@code null} standing for the {@code null} literal
     * @throws IllegalArgumentException if one of the arguments is no valid value of that type, or one the mapping
     *                                  of the property cannot hold
     * @see #parse(String, Class)
     */
    public List<@Nullable Object> values() {
        return arguments().stream()
                .map(this::read)
                .toList();
    }

    /**
     * Reads an argument as the type of the compared property and checks the mapping of that property can convert
     * it, an attribute converter being free to refuse a value of the very type it converts.
     *
     * @param argument The argument to read
     * @return The corresponding value, or {@code null} when the argument is the {@code null} literal
     * @throws IllegalArgumentException if the argument is no valid value of that type, or one the mapping of the
     *                                  property cannot hold
     */
    private @Nullable Object read(String argument) {
        Object value = parse(argument, type());
        if (value == null) {
            return null;
        }
        requireConvertible(argument, value);
        return cut(value);
    }

    /**
     * Cuts a time to the digits of a second it is bound with, to which Hibernate or the driver of the database would round
     * it: the last nanosecond of a day would become the midnight after it, or the one before it for a time of day.
     *
     * @param value The value to compare the property to
     * @return The corresponding time, anything else being given back as it is
     */
    private Object cut(Object value) {
        if (value instanceof Timestamp timestamp) {
            return Timestamp.from(timestamp.toInstant().with(NANO_OF_SECOND, cut(timestamp.getNanos())));
        }
        if (value instanceof Temporal time && time.isSupported(NANO_OF_SECOND)) {
            return time.with(NANO_OF_SECOND, cut(time.get(NANO_OF_SECOND)));
        }
        return value;
    }

    /**
     * Cuts the fraction of a second to the digits the values of the compared property are bound with.
     *
     * @param nanoseconds The fraction, in nanoseconds
     * @return The corresponding fraction
     */
    private int cut(int nanoseconds) {
        int unit = (int) Math.pow(10, 9.0 - digits());
        return nanoseconds - nanoseconds % unit;
    }

    /**
     * Gets how many digits of a second the values of the compared property are bound with.
     *
     * @return The corresponding number of digits, nine when no digit is rounded
     */
    private int digits() {
        JdbcMapping mapping = mapping();
        if (mapping != null && !mapping.getJdbcType().isTemporal()) {
            // An attribute converter stores the time as a text or a number, which holds every digit
            return 9;
        }
        if (mapping != null && mapping.getJdbcType().getDdlTypeCode() == Types.TIME) {
            // Bound as a java.sql.Time, which holds milliseconds
            return 3;
        }
        Dialect database = database();
        return database != null && ROUNDING.stream().anyMatch(type -> type.isInstance(database)) ? database.getDefaultTimestampPrecision() : 9;
    }

    /**
     * Checks that the mapping of the compared property can convert a value into the one its column holds, which
     * an attribute converter is free to refuse: a string a converter stores as the number it spells would
     * otherwise fail the statement while binding it, with the very exception raised here, which an API layer
     * answers with a 500. So would a value the database in use does not hold.
     *
     * @param argument The argument the value was read from, which the message quotes
     * @param value    The value to convert
     * @throws IllegalArgumentException if the converter of the property refuses the value, or if the database does not hold
     *                                  what it is converted into
     */
    private void requireConvertible(String argument, Object value) {
        BasicValueConverter<Object, ?> converter = converter();
        try {
            requireHeld(converter == null ? value : converter.toRelationalValue(value));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot filter on property %s with argument '%s', which the property cannot hold"
                    .formatted(selector(), abbreviate(argument, MAX_QUOTED_LENGTH)), quotable(e));
        }
    }

    /**
     * Checks that the database in use holds a value, which would otherwise fail the statement: SQL Server holds the 38 digits
     * of a number before its decimal point, and Oracle 126 of them, no number closer to zero than 1e-130 and no text of more
     * than 32,767 bytes, but for a large object.
     *
     * @param stored The value the column of the compared property would hold, {@code null} for none
     * @throws IllegalArgumentException if the database in use does not hold the value
     */
    private void requireHeld(@Nullable Object stored) {
        Dialect database = database();
        JdbcMapping mapping = mapping();
        if (stored instanceof String text && mapping != null && isCharacterType(mapping.getJdbcType().getDdlTypeCode())) {
            // The order mark of UTF-16 makes room for the dot the pattern of a padded text starts with
            requireNoLongText(text, mapping.getJdbcType().isNationalized() ? UTF_16 : UTF_8);
        }
        if (stored instanceof Number number && mapping != null && mapping.getJdbcType().isDecimal()) {
            BigDecimal decimal = switch (number) {
                case BigDecimal exact -> exact;
                case BigInteger integer -> new BigDecimal(integer);
                default -> BigDecimal.valueOf(number.doubleValue());
            };
            int digits = decimal.precision() - decimal.scale();
            boolean held = switch (database) {
                case OracleDialect oracle -> digits <= 126 && digits > -130;
                case AbstractTransactSQLDialect transact -> digits <= 38;
                case null, default -> true;
            };
            if (!held && decimal.signum() != 0) {
                throw new IllegalArgumentException("Expected a number the database holds, got one around 1e" + (digits - 1));
            }
        }
    }

    /**
     * Refuses a text of more bytes than Oracle compares, which would fail the statement whatever it is compared to.
     *
     * @param text    The text to check
     * @param charset What Oracle is sent the text in, a national one taking two bytes for each character
     * @throws IllegalArgumentException if Oracle is the database in use and does not compare the text
     */
    private void requireNoLongText(String text, Charset charset) {
        if (database() instanceof OracleDialect && text.getBytes(charset).length > 32_767) {
            throw new IllegalArgumentException("Cannot filter on property %s with a text of more than 32767 bytes".formatted(selector()));
        }
    }

    /**
     * Gets the text the column of the compared property holds for the given one, which an attribute converter may store
     * as another.
     *
     * @param text The text the property is compared to
     * @return The corresponding text, or the given one when no converter stores it as a text
     */
    String stored(String text) {
        BasicValueConverter<Object, ?> converter = converter();
        Object stored = converter == null ? text : converter.toRelationalValue(text);
        return stored instanceof String || stored instanceof Character ? stored.toString() : text;
    }

    /**
     * Tells whether the column of the compared property is of a fixed length, padding a shorter text with spaces.
     *
     * @return {@code true} for a column Hibernate knows as {@code char} or {@code nchar}, {@code false} otherwise
     */
    boolean isPadded() {
        JdbcMapping mapping = mapping();
        return mapping != null && (mapping.getJdbcType().getDdlTypeCode() == Types.CHAR || mapping.getJdbcType().getDdlTypeCode() == Types.NCHAR);
    }

    /**
     * Gets what the column of the compared property equals when it holds the given value: the value itself, unless Oracle
     * holds it in a padded column, whose padding it only ignores next to another text of fixed length. The value is then
     * cast to such a text, of the 500 characters one may hold whatever their alphabet, but for a longer one.
     *
     * @param value The value to compare the property to, {@code null} for none
     * @return The corresponding value or expression
     */
    @Nullable Object held(@Nullable Object value) {
        JdbcMapping mapping = mapping();
        if (value == null || mapping == null || !isPadded() || !(database() instanceof OracleDialect)) {
            return value;
        }
        BasicValueConverter<Object, ?> converter = converter();
        Object stored = converter == null ? value : converter.toRelationalValue(value);
        if (stored instanceof String text && text.length() > 500) {
            return value;
        }

        // Bound as an equality binds it, through the converter of the property
        Expression<?> bound = ((SqmComparisonPredicate) criteriaBuilder.equal(path(), value)).getRightHandExpression();
        if ("".equals(stored)) {
            // An empty text is a null for Oracle
            bound = criteriaBuilder.literal(" ");
        } else if (!(bound instanceof ParameterExpression)) {
            // Written into the statement, as hibernate.criteria.value_handling_mode may ask, a text has a fixed length
            return value;
        }
        String type = mapping.getJdbcType().getDdlTypeCode() == Types.NCHAR ? "nchar(500)" : "char(500 char)";
        return ((HibernateCriteriaBuilder) criteriaBuilder).sql("cast(? as " + type + ")", String.class, bound);
    }

    /**
     * Gets what converts the values of the compared property into those its column holds.
     *
     * @return The corresponding converter, or {@code null} when the mapping of the property has none
     */
    @SuppressWarnings("unchecked")
    private @Nullable BasicValueConverter<Object, ?> converter() {
        return mapping() instanceof ConvertedBasicType<?> converted ? (BasicValueConverter<Object, ?>) converted.getValueConverter() : null;
    }

    /**
     * Gets how the values of the compared property are bound.
     *
     * @return The corresponding mapping, or {@code null} for a property of several columns, such as an association, or with
     * another persistence provider than Hibernate
     */
    private @Nullable JdbcMapping mapping() {
        // The node type of an attribute a generic superclass declares is the erasure of its type parameter
        return path() instanceof SqmPath<?> compared && compared.getResolvedModel().getPathType() instanceof JdbcMapping mapping ? mapping : null;
    }

    /**
     * Reads an argument as the given type, with the {@link ArgumentParser} of the dialect, refusing beforehand
     * what no query should run with, whatever that parser is:
     * <ul>
     *     <li>a collection or a map as a whole, {@code null} included, which no argument compares to and which
     *     the persistence provider may only refuse once it renders the statement;</li>
     *     <li>an argument holding a NUL character, which PostgreSQL refuses in any text, failing the statement.</li>
     * </ul>
     * The {@code null} literal of the RSQL convention, whatever its case, is read as {@code null} rather than
     * handed over to the parser, so that {@code ==} and {@code !=} compare the property to nothing.
     * <p>
     * Whatever the parser gives back is checked to be a value of the very type it was asked to read, and to be a
     * value at all, which a parser of its own is free to get wrong: a value of another type would be compared to
     * the property anyway, silently by an ordering comparison, and bound as a parameter no column holds, where
     * nothing at all would compare the property to {@code null} as the {@code null} literal does.
     *
     * @param argument The argument to read
     * @param type     The type to read it as, a primitive being read as its wrapper
     * @return The corresponding value, or {@code null} when the argument is the {@code null} literal
     * @throws IllegalArgumentException if the argument is no valid value of that type, this being a filter an API
     *                                  consumer sent, or if the parser of the dialect read it as another type or
     *                                  as no value at all
     */
    public @Nullable Object parse(String argument, Class<?> type) {
        Class<?> target = primitiveToWrapper(type);
        if (Collection.class.isAssignableFrom(target) || Map.class.isAssignableFrom(target)) {
            throw new IllegalArgumentException("Cannot filter on collection property " + selector());
        }
        requireNoNul(argument);
        if (isNull(argument)) {
            return null;
        }
        Object value;
        try {
            value = dialect.argumentParser().parse(argument, target);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot filter on property %s with argument '%s', not a valid %s"
                    .formatted(selector(), abbreviate(argument, MAX_QUOTED_LENGTH), target.getSimpleName()), quotable(e));
        }
        if (value == null) {
            // Only a parser of its own gives nothing back, the null literal having been read above: the argument
            // would otherwise mean the very literal it is not, so that name!=Geisha would match every named
            // coffee, Geisha included, rather than telling the consumer their argument was read as no value
            throw new IllegalArgumentException("Cannot filter on property %s with argument '%s', read as no value at all"
                    .formatted(selector(), abbreviate(argument, MAX_QUOTED_LENGTH)));
        }
        if (!target.isInstance(value)) {
            throw new IllegalArgumentException("Cannot filter on property %s with argument '%s', read as %s rather than %s"
                    .formatted(selector(), abbreviate(argument, MAX_QUOTED_LENGTH), value.getClass().getSimpleName(), target.getSimpleName()));
        }
        return value;
    }

    /**
     * Tells whether an argument is the {@code null} literal of the RSQL convention, whatever its case.
     *
     * @param argument The argument to check
     * @return {@code true} if the argument stands for the absence of a value, {@code false} otherwise
     */
    static boolean isNull(String argument) {
        return "null".equalsIgnoreCase(argument.trim());
    }

    /**
     * Refuses an argument holding a NUL character, which PostgreSQL refuses in any text, failing the statement
     * with the very exception an API layer answers with a 500.
     *
     * @param argument The argument to check
     * @throws IllegalArgumentException if it holds a NUL character
     */
    private void requireNoNul(String argument) {
        if (argument.indexOf(Character.MIN_VALUE) >= 0) {
            throw new IllegalArgumentException("Cannot filter on property %s with an argument holding a NUL character".formatted(selector()));
        }
    }

    /**
     * Turns an argument into the pattern of a {@code like}, where the {@code *} of the RSQL convention stands for
     * any characters as the {@code %} of SQL does, refusing a pattern holding more wildcards than
     * {@link #MAX_WILDCARDS}, which a database may take seconds to match. Those ending a pattern match the rest of
     * a value at once, whatever its length, and are not counted.
     * <p>
     * A pattern holding a NUL character is refused as well: the predicate of an operator of its own builds its
     * {@code like} from a raw argument, which no {@link #parse(String, Class)} has read. A bracket stands for itself, also
     * on SQL Server, where the pattern escapes it. SQL Server fails a statement holding a pattern of more than 4,000
     * characters, and Oracle one of more than 32,767 bytes, which is refused there, whatever it is matched against.
     *
     * @param argument The argument to turn into a pattern
     * @return The corresponding pattern
     * @throws IllegalArgumentException if the argument holds more wildcards than {@link #MAX_WILDCARDS} or a NUL character,
     *                                  or if the database in use matches no pattern as long
     */
    public String pattern(String argument) {
        requireNoNul(argument);
        long wildcards = stripEnd(argument, WILDCARDS).chars()
                .filter(character -> WILDCARDS.indexOf(character) >= 0)
                .count();
        if (wildcards > MAX_WILDCARDS) {
            throw new IllegalArgumentException("Cannot filter on property %s with a pattern of more than %d wildcards".formatted(selector(), MAX_WILDCARDS));
        }
        String pattern = argument.replace('*', '%');
        Dialect database = database();
        if (database instanceof AbstractTransactSQLDialect) {
            // A set holding nothing but the bracket, which would otherwise start one, such as [a-e]
            pattern = pattern.replace("[", "[[]");
            if (pattern.length() > database.getMaxNVarcharLength()) {
                throw new IllegalArgumentException("Cannot filter on property %s with a pattern of more than %d characters".formatted(selector(), database.getMaxNVarcharLength()));
            }
        }
        requireNoLongText(pattern, UTF_8);
        return pattern;
    }

    /**
     * Gets the database in use, as Hibernate describes it.
     *
     * @return The corresponding dialect, or {@code null} with another persistence provider
     */
    private @Nullable Dialect database() {
        return criteriaBuilder instanceof NodeBuilder builder ? builder.getTypeConfiguration().getCurrentBaseSqlTypeIndicators().getDialect() : null;
    }

    /**
     * Builds the exception refusing this comparison, for a property its operator cannot compare, such as an
     * association ordered by {@code =gt=} or a string the persistence provider does not hold as text.
     *
     * @return The exception to throw
     */
    public IllegalArgumentException unsupported() {
        return unsupported(null);
    }

    /**
     * Builds the exception refusing this comparison, carrying what the persistence provider raised for it.
     *
     * @param cause The exception to carry, or {@code null}, left out when its message repeats a long argument
     * @return The exception to throw
     * @see #unsupported()
     */
    public IllegalArgumentException unsupported(@Nullable Throwable cause) {
        return new IllegalArgumentException("Cannot filter on property %s with %s".formatted(selector(), operator()), quotable(cause));
    }

    /**
     * Leaves out the cause of a refusal when it repeats a long argument, itself or in a cause of its own.
     *
     * @param cause The exception raised for the comparison, or {@code null}
     * @return The exception to carry, or {@code null}
     */
    private static @Nullable Throwable quotable(@Nullable Throwable cause) {
        return getThrowableList(cause).stream().anyMatch(raised -> length(raised.getMessage()) > MAX_MESSAGE_LENGTH) ? null : cause;
    }

}
