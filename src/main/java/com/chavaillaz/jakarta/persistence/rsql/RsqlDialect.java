package com.chavaillaz.jakarta.persistence.rsql;

import static com.chavaillaz.jakarta.persistence.rsql.RsqlComparison.MAX_MESSAGE_LENGTH;
import static org.apache.commons.lang3.ClassUtils.primitiveToWrapper;
import static org.apache.commons.lang3.StringUtils.abbreviateMiddle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import cz.jirutka.rsql.parser.ParseException;
import cz.jirutka.rsql.parser.RSQLParser;
import cz.jirutka.rsql.parser.RSQLParserException;
import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import cz.jirutka.rsql.parser.ast.Node;
import cz.jirutka.rsql.parser.ast.RSQLOperators;
import org.jspecify.annotations.Nullable;

/**
 * The RSQL a repository accepts: the comparison operators its queries may use, the predicate each of them builds,
 * how the arguments of a comparison are read and how many attributes a query may name.
 * <p>
 * {@link #DEFAULT} holds the operators of the RSQL specification, {@code ==}, {@code !=}, {@code =gt=},
 * {@code =ge=}, {@code =lt=}, {@code =le=}, {@code =in=} and {@code =out=}, with their alternatives {@code >},
 * {@code >=}, {@code <} and {@code <=}, along with {@code =null=} and {@code =notnull=}, reads the arguments with
 * {@link ArgumentParser#DEFAULT} and allows 100 attributes. A dialect is immutable: each {@code with} method returns
 * a new one, so that a repository holds it in a constant and hands it over to every query:
 * <pre>{@code
 * private static final ComparisonOperator LIKE = new ComparisonOperator("=like=", Arity.nary(1));
 *
 * private static final RsqlDialect DIALECT = RsqlDialect.DEFAULT
 *         .withOperator(LIKE, comparison -> ...)
 *         .withArgumentType(Money.class, Money::parse);
 *
 * @Override
 * protected RsqlDialect rsqlDialect() {
 *     return DIALECT;
 * }
 * }</pre>
 * The {@link #parser()} accepts exactly the operators of the dialect, so that an operator it does not know is
 * refused while the query is parsed, before anything is translated, and {@link #parse(String)} guards the stack
 * of that parser against a query nesting its parentheses too deeply, and the logs against its longest messages.
 */
public final class RsqlDialect {

    /**
     * The number of attributes a query may name by default, more than a filter written by hand needs.
     */
    private static final int DEFAULT_MAX_ATTRIBUTES = 100;

    /**
     * The RSQL of the specification, whose arguments are read by {@link ArgumentParser#DEFAULT} and whose queries
     * name 100 attributes at most.
     */
    public static final RsqlDialect DEFAULT = new RsqlDialect(defaultPredicates(), ArgumentParser.DEFAULT, DEFAULT_MAX_ATTRIBUTES);

    /**
     * The number of levels the parentheses of an RSQL query may be nested to, far more than any filter written by
     * hand or by a query builder needs: the parser, the translation into predicates and the persistence provider
     * all recurse into each level, so that a few kilobytes of parentheses would otherwise overflow the stack.
     *
     * @see #parse(String)
     */
    public static final int MAX_NESTING_DEPTH = 64;

    /**
     * The number of characters an RSQL query may hold, far more than a filter needs: the time the parser takes to read
     * an argument or a selector grows with the square of its length, and reaches seconds from a few megabytes on.
     */
    private static final int MAX_LENGTH = 500_000;

    private final Map<ComparisonOperator, ComparisonPredicate> predicates;

    private final ArgumentParser argumentParser;

    private final int maxAttributes;

    private final RSQLParser parser;

    private RsqlDialect(Map<ComparisonOperator, ComparisonPredicate> predicates, ArgumentParser argumentParser, int maxAttributes) {
        this.predicates = Map.copyOf(predicates);
        this.argumentParser = argumentParser;
        this.maxAttributes = maxAttributes;
        // Built once, a parser being immutable, and from the very operators this dialect translates
        this.parser = new RSQLParser(Set.copyOf(predicates.keySet()));
    }

    /**
     * Builds the predicates of the RSQL operators, {@code =null=} and {@code =notnull=} included, which the
     * parser of the specification also accepts.
     *
     * @return The predicate of each operator
     */
    private static Map<ComparisonOperator, ComparisonPredicate> defaultPredicates() {
        Map<ComparisonOperator, ComparisonPredicate> predicates = new LinkedHashMap<>();
        predicates.put(RSQLOperators.EQUAL, ComparisonPredicates::equal);
        predicates.put(RSQLOperators.NOT_EQUAL, ComparisonPredicates::notEqual);
        predicates.put(RSQLOperators.GREATER_THAN, ordering(ComparisonPredicates::greaterThan));
        predicates.put(RSQLOperators.GREATER_THAN_OR_EQUAL, ordering(ComparisonPredicates::greaterThanOrEqual));
        predicates.put(RSQLOperators.LESS_THAN, ordering(ComparisonPredicates::lessThan));
        predicates.put(RSQLOperators.LESS_THAN_OR_EQUAL, ordering(ComparisonPredicates::lessThanOrEqual));
        predicates.put(RSQLOperators.IN, ComparisonPredicates::in);
        predicates.put(RSQLOperators.NOT_IN, ComparisonPredicates::notIn);
        predicates.put(RSQLOperators.IS_NULL, ComparisonPredicates::isNull);
        predicates.put(RSQLOperators.NOT_NULL, ComparisonPredicates::isNotNull);
        return predicates;
    }

    /**
     * Has an operator ordering a property refuse a large object whatever it is compared to, since not every database
     * orders one.
     *
     * @param predicate The predicate of the operator
     * @return The predicate refusing a large object first
     */
    private static ComparisonPredicate ordering(ComparisonPredicate predicate) {
        return comparison -> {
            comparison.requireNoLargeObject();
            return predicate.toPredicate(comparison);
        };
    }

    /**
     * Adds an operator to this dialect, or replaces the predicate of one it already holds, such as to compare a
     * string without ignoring its case.
     *
     * @param operator  The operator, whose symbol the queries use and whose arity the parser checks
     * @param predicate The predicate a comparison using it builds
     * @return The corresponding dialect
     * @throws IllegalArgumentException if another operator of this dialect shares one of its symbols
     */
    public RsqlDialect withOperator(ComparisonOperator operator, ComparisonPredicate predicate) {
        Map<ComparisonOperator, ComparisonPredicate> operators = new LinkedHashMap<>(predicates);
        // Removed first, an operator being keyed by its primary symbol alone, so that its alternatives are the
        // ones of the given operator rather than those of the replaced one
        operators.remove(operator);
        operators.put(operator, predicate);
        return new RsqlDialect(operators, argumentParser, maxAttributes);
    }

    /**
     * Removes an operator from this dialect, the parser refusing a query using it from there on, such as to keep
     * the API consumers from sending the {@code =out=} a database cannot answer with an index.
     *
     * @param operator The operator to remove, identified by its primary symbol
     * @return The corresponding dialect
     * @throws IllegalArgumentException if it is the last operator of this dialect, a parser accepting none being
     *                                  of no use
     */
    public RsqlDialect withoutOperator(ComparisonOperator operator) {
        Map<ComparisonOperator, ComparisonPredicate> operators = new LinkedHashMap<>(predicates);
        operators.remove(operator);
        return new RsqlDialect(operators, argumentParser, maxAttributes);
    }

    /**
     * Teaches this dialect a type of its own, such as a value type of the application or one behind an attribute
     * converter, whose arguments the given parser reads.
     * <p>
     * The type is matched as the very type of the compared property, a primitive being matched as its wrapper,
     * and nothing else is changed: the arguments of every other type are still read as they were, and the checks
     * applying to any argument still apply, see {@link RsqlComparison#parse(String, Class)}.
     *
     * @param <T>    The type to read
     * @param type   The type to read, as the metamodel reports it for the compared property
     * @param parser The parser reading an argument as that type, raising a {@link RuntimeException} rather than
     *               giving {@code null} back for an argument that is no valid value of it
     * @return The corresponding dialect
     */
    public <T> RsqlDialect withArgumentType(Class<T> type, Function<String, ? extends T> parser) {
        Class<?> target = primitiveToWrapper(type);
        ArgumentParser others = argumentParser;
        return withArgumentParser((argument, parsed) -> parsed.equals(target) ? parser.apply(argument) : others.parse(argument, parsed));
    }

    /**
     * Replaces the parser reading the arguments of the comparisons.
     * <p>
     * Prefer {@link #withArgumentType(Class, Function)}, which teaches the default parser a type of its own:
     * that parser refuses the arguments {@link ArgumentParser#DEFAULT} documents, which a parser replacing it
     * would have to refuse as well.
     *
     * @param argumentParser The parser to read the arguments with
     * @return The corresponding dialect
     */
    public RsqlDialect withArgumentParser(ArgumentParser argumentParser) {
        return new RsqlDialect(predicates, argumentParser, maxAttributes);
    }

    /**
     * Sets how many attributes a query may name, 100 by default: a few kilobytes are enough to send thousands of
     * comparisons, each of which the database has to plan and to evaluate, whatever its tables hold.
     * <p>
     * An attribute counts one, and four times as much for each collection its selector goes through before it:
     * {@code roaster.name==Kaldi} counts 2 and {@code notes.flavour==Citrus} 5, as does
     * {@code certifications==Organic}, whose elements are compared. A comparison counts once however many arguments
     * it has, a query holding 2,000 of them at most. An association compared as a whole and an operator of your own count
     * four times as much once they reach through something, since they may join more than that, and so does an association
     * which may be softly deleted, see {@link RsqlFilter}.
     *
     * @param maxAttributes The number of attributes a query may name
     * @return The corresponding dialect
     * @throws IllegalArgumentException if the number is not positive, as no query could be sent at all
     */
    public RsqlDialect withMaxAttributes(int maxAttributes) {
        if (maxAttributes < 1) {
            throw new IllegalArgumentException("Cannot limit an RSQL query to %d attributes".formatted(maxAttributes));
        }
        return new RsqlDialect(predicates, argumentParser, maxAttributes);
    }

    /**
     * Gets the operators of this dialect, which its {@link #parser()} accepts.
     *
     * @return The operators of this dialect
     */
    public Set<ComparisonOperator> operators() {
        return predicates.keySet();
    }

    /**
     * Gets the predicate an operator builds, to reuse the meaning of a default operator for one of your own, such
     * as an alternative symbol.
     *
     * @param operator The operator, identified by its primary symbol
     * @return The corresponding predicate, or {@code null} if this dialect does not hold that operator
     */
    public @Nullable ComparisonPredicate predicate(ComparisonOperator operator) {
        return predicates.get(operator);
    }

    /**
     * Tells whether this dialect holds a predicate, whichever operator builds it.
     *
     * @param predicate The predicate to look for
     * @return {@code true} if one of the operators of this dialect builds it, {@code false} otherwise
     */
    boolean holds(ComparisonPredicate predicate) {
        return predicates.containsValue(predicate);
    }

    /**
     * Gets the parser reading the arguments of the comparisons as the type of their property.
     *
     * @return The parser of the arguments
     */
    public ArgumentParser argumentParser() {
        return argumentParser;
    }

    /**
     * Gets the number of attributes a query may name, a {@link RsqlFilter} refusing one that names more.
     *
     * @return The number of attributes a query may name
     */
    int maxAttributes() {
        return maxAttributes;
    }

    /**
     * Gets the parser converting the RSQL queries into nodes, accepting exactly the operators of this dialect.
     * <p>
     * Parse the queries sent by the API consumers with {@link #parse(String)} rather than with this parser itself,
     * whose stack a few kilobytes of parentheses are enough to overflow, and whose messages repeat what they refuse as a
     * whole.
     *
     * @return The parser of this dialect, shared since it is immutable
     */
    public RSQLParser parser() {
        return parser;
    }

    /**
     * Parses an RSQL query into the nodes a {@link RsqlFilter} is resolved from, refusing a query of more than 500,000
     * characters, or nesting its parentheses deeper than {@value #MAX_NESTING_DEPTH} levels, before the parser reads
     * it. The message refusing a query is shortened when it repeats a long part of it.
     *
     * @param rsql The RSQL query to parse
     * @return The corresponding nodes
     * @throws RSQLParserException      if the query is not valid RSQL, or uses an operator this dialect does not hold
     * @throws IllegalArgumentException if the query holds more than 500,000 characters, or nests its parentheses deeper
     *                                  than {@value #MAX_NESTING_DEPTH} levels
     */
    public Node parse(String rsql) {
        if (rsql.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Cannot filter with an RSQL query of more than %d characters".formatted(MAX_LENGTH));
        }
        requireNestingDepth(rsql);
        try {
            return parser.parse(rsql);
        } catch (RSQLParserException e) {
            if (e.getMessage().length() <= MAX_MESSAGE_LENGTH) {
                throw e;
            }
            // Its middle is what the parser repeats of the query, between the position and what was expected there
            throw new RSQLParserException(new ParseException(abbreviateMiddle(e.getCause().getMessage(), "...", MAX_MESSAGE_LENGTH)));
        }
    }

    /**
     * Checks how deep the parentheses of an RSQL query are nested, counting them as the parser tokenizes them: a
     * parenthesis within a quoted argument, where a backslash escapes the next character, nests nothing.
     * <p>
     * A parenthesis closing one that was never opened is counted as the nothing it closes, rather than as a level
     * to open again, so that what is checked is what the query nests and never what the parser happens to refuse
     * first.
     *
     * @param rsql The RSQL query to check
     * @throws IllegalArgumentException if the query nests its parentheses deeper than {@value #MAX_NESTING_DEPTH}
     *                                  levels
     */
    private static void requireNestingDepth(String rsql) {
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int index = 0; index < rsql.length(); index++) {
            char character = rsql.charAt(index);
            if (escaped) {
                escaped = false;
            } else if (quote != 0) {
                escaped = character == '\\';
                if (character == quote) {
                    quote = 0;
                }
            } else if (character == '"' || character == '\'') {
                quote = character;
            } else if (character == '(') {
                depth++;
                if (depth > MAX_NESTING_DEPTH) {
                    throw new IllegalArgumentException("Cannot filter with an RSQL query nesting its parentheses deeper than %d levels".formatted(MAX_NESTING_DEPTH));
                }
            } else if (character == ')' && depth > 0) {
                depth--;
            }
        }
    }

}
