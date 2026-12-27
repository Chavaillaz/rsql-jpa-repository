package com.chavaillaz.jakarta.persistence.rsql;

import static com.chavaillaz.jakarta.persistence.rsql.RsqlComparison.MAX_QUOTED_LENGTH;
import static jakarta.persistence.criteria.JoinType.INNER;
import static jakarta.persistence.criteria.JoinType.LEFT;
import static java.util.stream.Collectors.joining;
import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.apache.commons.lang3.reflect.TypeUtils.containsTypeVariables;
import static org.apache.commons.lang3.reflect.TypeUtils.getTypeArguments;
import static org.apache.commons.lang3.reflect.TypeUtils.unrollVariables;

import jakarta.persistence.criteria.From;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.metamodel.Attribute;
import jakarta.persistence.metamodel.CollectionAttribute;
import jakarta.persistence.metamodel.EmbeddableType;
import jakarta.persistence.metamodel.ListAttribute;
import jakarta.persistence.metamodel.ManagedType;
import jakarta.persistence.metamodel.MapAttribute;
import jakarta.persistence.metamodel.Metamodel;
import jakarta.persistence.metamodel.PluralAttribute;
import jakarta.persistence.metamodel.SetAttribute;
import jakarta.persistence.metamodel.SingularAttribute;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.hibernate.Version;
import org.hibernate.metamodel.MappingMetamodel;
import org.hibernate.metamodel.mapping.EntityAssociationMapping;
import org.hibernate.metamodel.mapping.EntityIdentifierMapping;
import org.hibernate.metamodel.mapping.ForeignKeyDescriptor;
import org.hibernate.metamodel.mapping.ModelPart;
import org.hibernate.metamodel.mapping.PluralAttributeMapping;
import org.hibernate.metamodel.model.domain.ManagedDomainType;
import org.hibernate.metamodel.model.domain.spi.JpaMetamodelImplementor;
import org.hibernate.persister.collection.CollectionPersister;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.query.sqm.mutation.internal.cte.CteMutationStrategy;
import org.hibernate.query.sqm.mutation.spi.SqmMultiTableMutationStrategy;
import org.hibernate.sql.ast.SqlAstJoinType;
import org.jspecify.annotations.Nullable;

/**
 * Selector of an RSQL comparison resolved against the metamodel: the entity attributes it navigates, and how each
 * of them is navigated once a query hands its root over.
 * <p>
 * The whole path is resolved against the metamodel before anything is built, so that a selector an API consumer
 * cannot navigate, such as one reaching through a basic attribute, is refused as the illegal argument it is rather
 * than left to the persistence provider. Each attribute is then navigated as its kind requires: an association or
 * a collection is joined, since only a join can be navigated further and a collection has its elements compared
 * one by one, where a basic attribute or an embeddable is read as a plain path. An embeddable is joined as well
 * when an association or a collection behind it has to be, only a {@link From} being joinable, which costs no join
 * in the emitted SQL.
 *
 * @see RsqlFilter
 */
final class PropertyPath {

    /**
     * The separator of the attributes of a nested selector, the dot of the RSQL convention, compiled since it is
     * also a regex metacharacter.
     */
    private static final Pattern NESTING_PATTERN = Pattern.compile(Pattern.quote("."));

    /**
     * The number of attributes a selector may be nested over, each one but the last being navigated with a join: a
     * selector comes from the API consumers, and associations leading back to the entity, such as the roaster of a
     * coffee and the coffees of a roaster, would otherwise let a selector repeating them join the same tables once
     * per attribute it names, until the stack or the heap of the application is exhausted.
     */
    private static final int MAX_ATTRIBUTES = 10;

    /**
     * How many times as much an attribute counts for each collection a selector goes through before it, whose
     * elements a database may have to read for each entity it filters, and those of a further one for each of them.
     */
    static final int COLLECTION_FACTOR = 4;

    private final String selector;

    private final List<Step> steps;

    private final Class<?> javaType;

    private final boolean plural;

    private final boolean managed;

    private final boolean nestable;

    private final boolean joins;

    private PropertyPath(String selector, List<Step> steps, Class<?> javaType, boolean plural, boolean managed, boolean nestable) {
        this.selector = selector;
        this.steps = List.copyOf(steps);
        this.javaType = javaType;
        this.plural = plural;
        this.managed = managed;
        this.nestable = nestable;
        this.joins = steps.stream().anyMatch(step -> step.join() != null);
    }

    /**
     * Resolves the selector of a comparison against the metamodel.
     *
     * @param metamodel  The metamodel the attributes are looked up in
     * @param entityType The type of the managed entity, which the path starts from
     * @param selector   The selector as the API consumer sent it, which the error messages name
     * @param property   The entity attribute path the selector resolves to, dot separated, or {@code null} when
     *                   the resolution returned nothing for it
     * @return The corresponding resolved path
     * @throws IllegalArgumentException if the resolution named no path, or if the path is nested over more than
     *                                  {@value #MAX_ATTRIBUTES} attributes, names an attribute the entity does not
     *                                  have, or reaches through an attribute that has none, such as a basic one
     */
    static PropertyPath resolve(Metamodel metamodel, Class<?> entityType, String selector, @Nullable String property) {
        if (property == null) {
            // The resolution returned nothing rather than raising, as the lookup of a map of properties does
            throw unknown(selector);
        }

        String[] names = NESTING_PATTERN.split(property);
        if (names.length == 0) {
            // The selector was made of nothing but separators, such as a single dot
            throw unknown(selector);
        }
        if (names.length > MAX_ATTRIBUTES) {
            // Refused before a single attribute is looked up, see MAX_ATTRIBUTES
            throw new IllegalArgumentException("Cannot filter on property %s: nested over more than %d attributes"
                    .formatted(abbreviate(selector, MAX_QUOTED_LENGTH), MAX_ATTRIBUTES));
        }

        List<Attribute<?, ?>> attributes = new ArrayList<>(names.length);
        ManagedType<?> owner = metamodel.managedType(entityType);
        for (String name : names) {
            if (owner == null) {
                // The previous attribute is basic, or holds basic elements, and has nothing to navigate
                throw unknown(selector);
            }
            Attribute<?, ?> attribute = attributeOf(owner, name, selector);
            attributes.add(attribute);
            owner = navigableType(attribute);
        }

        Attribute<?, ?> compared = attributes.get(attributes.size() - 1);
        List<Step> steps = steps(attributes, compared.isAssociation() && isRowCompared(metamodel, entityType, attributes));
        return new PropertyPath(selector, steps, javaTypeOf(entityType, attributes), compared instanceof PluralAttribute<?, ?, ?>, owner != null, isNestable(metamodel, entityType, attributes));
    }

    /**
     * Gets the attribute of the given name, as the illegal argument an unknown one is. One a generic superclass or
     * embeddable declares is given with the type its owner sets for it, which Hibernate keeps apart, the metamodel of
     * JPA reporting the erasure of its type parameter, such as {@link Object}.
     *
     * @param owner     The type the attribute is looked up on
     * @param name      The name of the attribute
     * @param selector  The selector the error message names
     * @return The corresponding attribute
     * @throws IllegalArgumentException if the type has no such attribute
     */
    private static Attribute<?, ?> attributeOf(ManagedType<?> owner, String name, String selector) {
        Attribute<?, ?> concrete = owner instanceof ManagedDomainType<?> type ? type.findConcreteGenericAttribute(name) : null;
        if (concrete != null) {
            return concrete;
        }
        try {
            return owner.getAttribute(name);
        } catch (IllegalArgumentException e) {
            // What the metamodel raises for an unknown attribute, which an API consumer is free to send
            throw unknown(selector, e);
        }
    }

    /**
     * Gets the type the rest of a path is resolved against, which is the type of a singular attribute and the
     * element type of a collection, a collection having its elements compared and navigated.
     *
     * @param attribute The attribute to navigate
     * @return The corresponding managed type, or {@code null} when nothing can be navigated behind the attribute
     */
    private static @Nullable ManagedType<?> navigableType(Attribute<?, ?> attribute) {
        jakarta.persistence.metamodel.Type<?> type = attribute instanceof PluralAttribute<?, ?, ?> plural
                ? plural.getElementType()
                : ((SingularAttribute<?, ?>) attribute).getType();
        return type instanceof ManagedType<?> managed ? managed : null;
    }

    /**
     * Gets the Java type of the compared values, which is the element type of a collection. Hibernate before 7.3 reports
     * a {@link java.util.Date} as the type of {@code java.sql} it binds it as, whose arguments are written otherwise.
     *
     * @param entityType The type of the managed entity, which the path starts from
     * @param attributes The attributes of the path, in order
     * @return The corresponding type
     */
    private static Class<?> javaTypeOf(Class<?> entityType, List<Attribute<?, ?>> attributes) {
        Attribute<?, ?> compared = attributes.get(attributes.size() - 1);
        Class<?> type = compared instanceof PluralAttribute<?, ?, ?> plural ? plural.getBindableJavaType() : compared.getJavaType();
        boolean date = java.util.Date.class.isAssignableFrom(type) && declaredTypeOf(entityType, attributes) == java.util.Date.class;
        return date ? java.util.Date.class : type;
    }

    /**
     * Gets the type the compared attribute is declared with, the one of its elements for a collection. A type parameter
     * is replaced by what the entity sets for it, or the attribute leading to a generic embeddable.
     *
     * @param entityType The type of the managed entity, which the path starts from
     * @param attributes The attributes of the path, in order
     * @return The corresponding type, or {@code null} when nothing tells it
     */
    private static @Nullable Type declaredTypeOf(Class<?> entityType, List<Attribute<?, ?>> attributes) {
        int last = attributes.size() - 1;
        Attribute<?, ?> attribute = attributes.get(last);
        Member member = attribute.getJavaMember();
        Type declared = switch (member) {
            case Field field -> field.getGenericType();
            case Method getter -> getter.getGenericReturnType();
            case null, default -> null;
        };
        if (attribute.isCollection() && declared instanceof ParameterizedType collection) {
            Type[] arguments = collection.getActualTypeArguments();
            declared = arguments[arguments.length - 1];
        }
        if (declared == null || !containsTypeVariables(declared)) {
            return declared;
        }
        Type owner = last == 0 ? entityType : declaredTypeOf(entityType, attributes.subList(0, last));
        return owner == null ? null : unrollVariables(getTypeArguments(owner, member.getDeclaringClass()), declared);
    }

    /**
     * Decides how each attribute of a path is navigated, walking it backwards since an embeddable only has to be
     * joined when something behind it is. An association is left joined, what is behind one that is not set being null,
     * but not where the path goes through a collection behind it, an element of which has to exist: Hibernate supports no
     * outer join there in a subquery starting from a join of another query.
     *
     * @param attributes  The attributes of the path, in order
     * @param rowCompared {@code true} to join the compared association as well, {@code false} to read it as a plain path
     * @return The corresponding steps, in the same order
     */
    private static List<Step> steps(List<Attribute<?, ?>> attributes, boolean rowCompared) {
        Step[] steps = new Step[attributes.size()];
        boolean joinsBehind = false;
        boolean collectionBehind = false;
        for (int index = attributes.size() - 1; index >= 0; index--) {
            Attribute<?, ?> attribute = attributes.get(index);
            boolean last = index == attributes.size() - 1;
            boolean joined = attribute instanceof PluralAttribute<?, ?, ?>
                    || (attribute.isAssociation() && (!last || rowCompared))
                    || (isEmbedded(attribute) && joinsBehind);
            JoinType join = attribute.isAssociation() && !attribute.isCollection() && !collectionBehind ? LEFT : INNER;
            steps[index] = new Step(attribute, joined ? join : null);
            joinsBehind = joinsBehind || joined;
            collectionBehind = collectionBehind || (attribute.isCollection() && !last);
        }
        return List.of(steps);
    }

    /**
     * Tells whether each collection of a path can be looked up in a subquery starting from an entity or a join of the
     * query it belongs to. Hibernate left joins a softly deleted collection whatever it is asked, which it does not
     * support there, and its version 7.1 fails with a {@link ClassCastException} when it compares two queries holding a
     * subquery that starts from a join, which it does to find the plan of a query it already ran.
     *
     * @param metamodel  The metamodel the attributes were looked up in
     * @param entityType The type of the managed entity, which the path starts from
     * @param attributes The attributes of the path, in order
     * @return {@code true} if the collections can be looked up that way, {@code false} otherwise
     */
    private static boolean isNestable(Metamodel metamodel, Class<?> entityType, List<Attribute<?, ?>> attributes) {
        return !Version.getVersionString().startsWith("7.1.") && IntStream.range(0, attributes.size())
                .filter(position -> attributes.get(position).isCollection())
                .mapToObj(position -> mappingOf(metamodel, entityType, attributes.subList(0, position + 1)))
                .noneMatch(PropertyPath::isLeftJoined);
    }

    /**
     * Tells whether Hibernate left joins a collection whatever it is asked, as it does a softly deleted one.
     *
     * @param collection The mapping of the collection
     * @return {@code false} if the collection is joined as it is asked, {@code true} otherwise
     */
    private static boolean isLeftJoined(@Nullable ModelPart collection) {
        return !(collection instanceof PluralAttributeMapping mapping)
                || mapping.determineSqlJoinType(null, SqlAstJoinType.INNER, false) != SqlAstJoinType.INNER;
    }

    /**
     * Tells whether Hibernate joins the row of the compared association rather than reading its foreign key, which may
     * lead to a row softly deleted, hidden by a restriction or missing. It would inner join it, and drop the entities
     * having none, so that the path left joins it instead. An association mapped by its other side has no foreign key to
     * read, and is left joined by Hibernate itself, but not always where that side shares the identifier of this one.
     *
     * @param metamodel  The metamodel the attributes were looked up in
     * @param entityType The type of the managed entity, which the path starts from
     * @param attributes The attributes of the path, in order
     * @return {@code true} if the row of the compared association has to be left joined, {@code false} otherwise
     */
    private static boolean isRowCompared(Metamodel metamodel, Class<?> entityType, List<Attribute<?, ?>> attributes) {
        return mappingOf(metamodel, entityType, attributes) instanceof EntityAssociationMapping association
                && !association.isFkOptimizationAllowed()
                && (association.getSideNature() == ForeignKeyDescriptor.Nature.KEY
                        || association.getTargetKeyPropertyNames().contains(EntityIdentifierMapping.ID_ROLE_NAME));
    }

    private static @Nullable ModelPart mappingOf(Metamodel metamodel, Class<?> entityType, List<Attribute<?, ?>> attributes) {
        MappingMetamodel mappings = mappings(metamodel);
        return mappings == null ? null : mappings.getEntityDescriptor(entityType).findByPath(attributes.stream().map(Attribute::getName).collect(joining(".")));
    }

    private static @Nullable MappingMetamodel mappings(Metamodel metamodel) {
        // The metamodel of an entity manager leads to the one its factory gives, which holds the mappings
        Metamodel holder = metamodel instanceof JpaMetamodelImplementor model ? model.getMappingMetamodel() : metamodel;
        return holder instanceof MappingMetamodel mappings ? mappings : null;
    }

    private static boolean isEmbedded(Attribute<?, ?> attribute) {
        return attribute.getPersistentAttributeType() == Attribute.PersistentAttributeType.EMBEDDED;
    }

    static IllegalArgumentException unknown(String selector) {
        return unknown(selector, null);
    }

    /**
     * Builds the exception refusing a selector, quoting it abbreviated as the arguments are, a selector being
     * consumer sent and unbounded as long as no resolution restricts it, see
     * {@link RsqlComparison#MAX_QUOTED_LENGTH}.
     *
     * @param selector The selector the message names
     * @param cause    The exception the metamodel raised for it, or {@code null}
     * @return The exception to throw
     */
    private static IllegalArgumentException unknown(String selector, @Nullable Throwable cause) {
        return new IllegalArgumentException("Cannot filter on unknown property " + abbreviate(selector, MAX_QUOTED_LENGTH), cause);
    }

    /**
     * Gets the selector of the comparison as the API consumer sent it, which the error messages name.
     *
     * @return The selector of the comparison
     */
    String selector() {
        return selector;
    }

    /**
     * Gets the Java type of the compared values, the element type when a collection is compared.
     *
     * @return The Java type of the compared values
     */
    Class<?> javaType() {
        return javaType;
    }

    /**
     * Tells whether the compared values are the elements of a collection.
     *
     * @return {@code true} for the elements of a collection, {@code false} otherwise
     */
    boolean plural() {
        return plural;
    }

    /**
     * Tells whether the compared values are entities or embeddables rather than basic values.
     *
     * @return {@code true} for a managed type, {@code false} for a basic one
     */
    boolean managed() {
        return managed;
    }

    /**
     * Tells whether a database orders the compared values, as it does those of a single column: basic values, and
     * embeddables of one of them only. The order of an entity or of any other embeddable is known to its class at most, but
     * for a date and time whose offset is held in a column of its own, which Hibernate describes as an embeddable.
     *
     * @return {@code true} for values a database orders, {@code false} otherwise
     */
    boolean ordered() {
        if (!managed || Temporal.class.isAssignableFrom(javaType)) {
            return true;
        }
        return attribute() instanceof SingularAttribute<?, ?> singular && singular.getType() instanceof EmbeddableType<?> type
                && type.getAttributes().stream().map(Attribute::getPersistentAttributeType).toList().equals(List.of(Attribute.PersistentAttributeType.BASIC));
    }

    /**
     * Tells whether the navigation joins anything, an association or a collection, in which case the comparison
     * belongs in a correlated subquery rather than in the query itself, see {@link RsqlFilter}.
     *
     * @return {@code true} if the navigation joins anything, {@code false} otherwise
     */
    boolean joins() {
        return joins;
    }

    /**
     * Tells whether a comparison has to require the element its property is read from. An entity having none is compared
     * as well where Hibernate left joins the collection, by a {@code null}, or by the key of a deleted element where a
     * join table still holds it.
     *
     * @param metamodel   The metamodel this path was resolved against
     * @param entityType  The type of the managed entity, which this path starts from
     * @param matchesNull {@code true} if the comparison may match a property having no value, {@code false} otherwise
     * @return {@code true} if the comparison may match an entity having no element, {@code false} otherwise
     */
    boolean needsElement(Metamodel metamodel, Class<?> entityType, boolean matchesNull) {
        OptionalInt last = collections().max();
        if (last.isEmpty()) {
            return false;
        }
        int behind = last.getAsInt() + 1;
        List<Attribute<?, ?>> attributes = navigated();
        ModelPart collection = mappingOf(metamodel, entityType, attributes.subList(0, behind));
        return isLeftJoined(collection) && (matchesNull || isElementKey(collection, attributes.get(behind)));
    }

    private List<Attribute<?, ?>> navigated() {
        return steps.stream().<Attribute<?, ?>>map(Step::attribute).toList();
    }

    /**
     * Tells whether an attribute of the elements of a collection belongs to the key a join table holds them by.
     *
     * @param collection The mapping of the collection
     * @param attribute  The attribute of the elements
     * @return {@code true} if the attribute is read from the join table, {@code false} if it is read from the element
     */
    private static boolean isElementKey(@Nullable ModelPart collection, Attribute<?, ?> attribute) {
        return collection instanceof PluralAttributeMapping mapping
                && mapping.getElementDescriptor() instanceof EntityAssociationMapping element
                && element.getTargetKeyPropertyNames().contains(attribute.getName());
    }

    /**
     * Tells whether this path reads a table a deletion empties before it looks for the entities to delete, as Hibernate
     * does with the one of each collection these entities hold in a table of its own. The tables are compared rather than
     * the collections, both sides of an association being read from the same one, and so an entity mapped on it. What
     * another subclass inherits counts as well then, although the deletion leaves it as it is.
     *
     * @param metamodel   The metamodel this path was resolved against
     * @param entityType  The type of the managed entity, which this path starts from
     * @param deletedType The type of the entities to delete
     * @return {@code true} if the deletion empties such a table first, {@code false} otherwise
     */
    boolean readsEmptied(Metamodel metamodel, Class<?> entityType, Class<?> deletedType) {
        MappingMetamodel mappings = mappings(metamodel);
        EntityPersister deleted = mappings == null ? null : mappings.getEntityDescriptor(deletedType);
        if (deleted == null || isListedFirst(deleted)) {
            return false;
        }

        Set<String> emptied = new HashSet<>();
        mappings.forEachCollectionDescriptor(collection -> {
            if (isEmptiedWith(deleted, collection)) {
                emptied.add(collection.getTableName());
            }
        });
        List<Attribute<?, ?>> attributes = navigated();
        return IntStream.rangeClosed(1, attributes.size())
                .mapToObj(length -> mappingOf(metamodel, entityType, attributes.subList(0, length)))
                .anyMatch(attribute -> emptied.contains(tableOf(attribute)));
    }

    /**
     * Tells whether Hibernate lists the entities to delete before it empties anything, as it only does for those held in
     * several tables: the ones of a subclass, the softly deleted ones, and any on a database whose statements can do both
     * at once, such as PostgreSQL.
     *
     * @param deleted The entity to delete
     * @return {@code true} if the entities are listed first, {@code false} otherwise
     */
    private static boolean isListedFirst(EntityPersister deleted) {
        SqmMultiTableMutationStrategy strategy = deleted.getSqmMultiTableMutationStrategy();
        return strategy != null
                && (deleted.getSuperMappingType() != null || deleted.getSoftDeleteMapping() != null || strategy instanceof CteMutationStrategy);
    }

    /**
     * Tells whether Hibernate empties a collection along with the entities to delete, which hold it in a table of its own.
     * From version 7.2 on, it leaves that to the database when the foreign key of the table cascades the deletion.
     *
     * @param deleted    The entity to delete
     * @param collection The collection
     * @return {@code true} if Hibernate empties the collection itself, {@code false} otherwise
     */
    private static boolean isEmptiedWith(EntityPersister deleted, CollectionPersister collection) {
        EntityPersister owner = collection.getOwnerEntityPersister();
        boolean held = deleted.isTypeOrSuperType(owner) || owner.isTypeOrSuperType(deleted);
        boolean cascaded = collection.isCascadeDeleteEnabled() && Stream.of("7.0.", "7.1.").noneMatch(Version.getVersionString()::startsWith);
        return held && !collection.isOneToMany() && !cascaded;
    }

    /**
     * Gets the table which holds what an attribute leads to: the elements of a collection, or the foreign key of an
     * association.
     *
     * @param attribute The mapping of the attribute
     * @return The table, or {@code null} for any other attribute, which is read from its entity
     */
    private static @Nullable String tableOf(@Nullable ModelPart attribute) {
        return switch (attribute) {
            case PluralAttributeMapping collection -> collection.getCollectionDescriptor().getTableName();
            case EntityAssociationMapping association -> association.getForeignKeyDescriptor().getKeyTable();
            case null, default -> null;
        };
    }

    /**
     * Counts the attributes this path names, one counting {@value #COLLECTION_FACTOR} times as much for each
     * collection before it. The elements of a compared collection count as an attribute behind it.
     *
     * @return The number of attributes, see {@link RsqlDialect#withMaxAttributes(int)}
     */
    int attributes() {
        int attributes = 0;
        int factor = 1;
        for (Step step : steps) {
            attributes += factor;
            if (step.attribute().isCollection()) {
                factor *= COLLECTION_FACTOR;
            }
        }
        return plural ? attributes + factor : attributes;
    }

    /**
     * Gets the compared attribute, the collection itself when its elements are compared.
     *
     * @return The compared attribute
     */
    Attribute<?, ?> attribute() {
        return steps.get(steps.size() - 1).attribute();
    }

    /**
     * Left joins the associations this path goes through before any collection. A comparison is about the very row of an
     * association, whose join is therefore shared with the other comparisons reaching through it.
     *
     * @param root  The root the path starts from
     * @param joins The associations joined on that root so far, by the attributes leading to them, to add the missing
     *              ones to
     * @return The join of the last of these associations, or the root itself when the path goes through none
     */
    From<?, ?> joinAssociations(From<?, ?> root, Map<List<?>, Join<?, ?>> joins) {
        From<?, ?> from = root;
        for (int position = 0; position < associations(); position++) {
            From<?, ?> parent = from;
            Step step = steps.get(position);
            from = joins.computeIfAbsent(steps.subList(0, position + 1), path -> step.joined(parent, LEFT));
        }
        return from;
    }

    /**
     * Gets what is left of this path once its {@link #joinAssociations(From, Map) associations are joined}.
     *
     * @return The rest of this path, which joins nothing unless it leads to a collection
     */
    PropertyPath behindAssociations() {
        return behind(associations());
    }

    /**
     * Tells whether this path leads to a collection, which it goes through or whose elements are compared.
     *
     * @return {@code true} if the path leads to a collection, {@code false} otherwise
     */
    boolean leadsToCollection() {
        return behindAssociations().joins();
    }

    /**
     * Tells whether this path compares the elements of a collection of the entity itself, and matches an empty one as
     * well, see {@link #orEmpty()}.
     *
     * @return {@code true} if an entity whose collection is empty matches, {@code false} otherwise
     */
    boolean matchesOwnEmpty() {
        return plural && steps.get(steps.size() - 1).join() == LEFT && associations() == 0 && collections().findAny().isEmpty();
    }

    /**
     * Tells whether what this path goes through can be joined on a root other paths start from as well, a collection
     * being looked up in a subquery from there. It is not where Hibernate does not support it, nor where an association
     * leads to a single collection: its elements belong to every entity having that association, and PostgreSQL would
     * read them again for each of these entities, until it has found enough of them for a page.
     *
     * @return {@code true} if the path can share a root, {@code false} if it needs one of its own
     */
    boolean sharesRoot() {
        return !leadsToCollection() || (nestable && (associations() == 0 || behindCollection() != null));
    }

    /**
     * Joins the first collection this path goes through, along with what leads to it.
     *
     * @param from The root or join the path starts from
     * @return The join of the collection
     */
    Join<?, ?> joinCollection(From<?, ?> from) {
        return (Join<?, ?>) navigate(from, steps.subList(0, collections().findFirst().orElseThrow() + 1));
    }

    /**
     * Gets what is left of this path once its {@link #joinCollection(From) first collection is joined}, when it goes
     * through another one from there to look up in a subquery.
     *
     * @return The rest of this path, or {@code null} when nothing is left to look up in another subquery
     */
    @Nullable PropertyPath behindCollection() {
        return nestable && collections().count() > 1 ? behind(collections().findFirst().orElseThrow() + 1) : null;
    }

    /**
     * Gets this path for a comparison matching an empty collection as well: its elements are left joined, so that the
     * compared value is {@code null} when there is none. Hibernate does not support that in a subquery starting from an
     * entity or a join of the query it belongs to, unless the path goes through another collection first.
     *
     * @return The corresponding path to the elements of the same collection
     */
    PropertyPath orEmpty() {
        List<Step> orEmpty = new ArrayList<>(steps);
        orEmpty.set(steps.size() - 1, new Step(attribute(), LEFT));
        return new PropertyPath(selector, orEmpty, javaType, plural, managed, nestable && collections().findAny().isPresent());
    }

    private PropertyPath behind(int position) {
        return new PropertyPath(selector, steps.subList(position, steps.size()), javaType, plural, managed, nestable);
    }

    /**
     * Counts the attributes up to the last association this path goes through before any collection.
     *
     * @return The number of attributes, zero when the path goes through no association first
     */
    private int associations() {
        int position = collections().findFirst().orElse(steps.size() - 1);
        while (position > 0 && !steps.get(position - 1).attribute().isAssociation()) {
            position--;
        }
        return position;
    }

    /**
     * Gets the position of each collection this path goes through, the compared one, whose elements are compared
     * rather than gone through, not being one of them.
     *
     * @return The corresponding positions, in order
     */
    private IntStream collections() {
        return IntStream.range(0, steps.size() - 1).filter(index -> steps.get(index).attribute().isCollection());
    }

    /**
     * Navigates every attribute but the compared one, from the root or join a query hands over.
     *
     * @param from The root or join the path starts from
     * @return The path the compared attribute is read or joined from
     */
    Path<?> parent(From<?, ?> from) {
        return navigate(from, steps.subList(0, steps.size() - 1));
    }

    private static Path<?> navigate(From<?, ?> from, List<Step> steps) {
        Path<?> path = from;
        for (Step step : steps) {
            path = step.navigate(path);
        }
        return path;
    }

    /**
     * Navigates the compared attribute itself, from the path its {@link #parent(From) parent} resolved to, which
     * is a join when its elements are compared.
     *
     * @param parent The path the compared attribute is read or joined from
     * @return The path of the compared values
     */
    Path<?> navigate(Path<?> parent) {
        return steps.get(steps.size() - 1).navigate(parent);
    }

    /**
     * A single attribute of a resolved path, and how it is navigated.
     *
     * @param attribute The attribute to navigate
     * @param join      How to join it, or {@code null} to read it as a plain path
     */
    private record Step(Attribute<?, ?> attribute, @Nullable JoinType join) {

        /**
         * Navigates this attribute from the given path.
         * <p>
         * A joined attribute is always reached from a {@link From}, by construction: the root of a query is one,
         * a join is one, and an embeddable carrying a joined attribute is joined as well.
         *
         * @param parent The path to navigate from
         * @return The corresponding path
         */
        private Path<?> navigate(Path<?> parent) {
            if (join == null) {
                return parent.get(attribute.getName());
            }
            Join<?, ?> joined = joined((From<?, ?>) parent, join);
            if (join == LEFT && attribute.isCollection()) {
                // Lets the database stop at the first element, which would otherwise read them all in search of a null one
                joined.on(joined.isNotNull());
            }
            return joined;
        }

        /**
         * Joins this attribute as it was resolved rather than by its name, which Hibernate looks up on the erasure of the
         * type parameter behind an association a generic superclass declares.
         *
         * @param from The root or join to join it from
         * @param type How to join it
         * @return The corresponding join
         */
        @SuppressWarnings({"rawtypes", "unchecked"})
        private Join<?, ?> joined(From from, JoinType type) {
            return switch (attribute) {
                case ListAttribute list -> from.join(list, type);
                case SetAttribute set -> from.join(set, type);
                case MapAttribute map -> from.join(map, type);
                case CollectionAttribute collection -> from.join(collection, type);
                default -> from.join((SingularAttribute) attribute, type);
            };
        }

    }

}
