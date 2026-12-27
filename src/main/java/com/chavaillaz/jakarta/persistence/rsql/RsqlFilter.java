package com.chavaillaz.jakarta.persistence.rsql;

import static com.chavaillaz.jakarta.persistence.rsql.PropertyPath.COLLECTION_FACTOR;
import static com.chavaillaz.jakarta.persistence.rsql.RsqlComparison.MAX_MESSAGE_LENGTH;
import static com.chavaillaz.jakarta.persistence.rsql.RsqlComparison.MAX_QUOTED_LENGTH;
import static org.apache.commons.lang3.StringUtils.abbreviate;

import jakarta.persistence.PersistenceException;
import jakarta.persistence.criteria.CommonAbstractCriteria;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaDelete;
import jakarta.persistence.criteria.From;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.PluralJoin;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import cz.jirutka.rsql.parser.ast.AndNode;
import cz.jirutka.rsql.parser.ast.ComparisonNode;
import cz.jirutka.rsql.parser.ast.LogicalNode;
import cz.jirutka.rsql.parser.ast.Node;
import cz.jirutka.rsql.parser.ast.OrNode;
import cz.jirutka.rsql.parser.ast.RSQLOperators;
import cz.jirutka.rsql.parser.ast.RSQLVisitor;
import org.hibernate.query.criteria.JpaTreatedPath;

/**
 * An RSQL query resolved against the model of an entity, ready to build its predicate on whichever root a query
 * hands over, as often as it hands one over.
 * <p>
 * Everything a malformed filter is refused for is refused while the query is resolved, before any predicate is
 * built: an operator the {@link RsqlDialect dialect} does not hold, a selector that names no attribute of the entity,
 * that reaches through an attribute having none or that is nested over more than 10 attributes, more attributes than
 * the dialect allows, and more than 2,000 arguments, one ordering an enumeration counting for each of its constants. The
 * arguments are read and the properties are navigated while a predicate is built, which happens before any statement is
 * issued.
 * <p>
 * The comparisons reaching through an association or a collection are evaluated in a correlated {@code exists}
 * subquery, a join of the query itself dropping the entities having no associated row, or repeating an entity once
 * per matching element. Those combined by the same operator share a subquery, which reads the entity once and left
 * joins each association once, however many of them reach through it: what is behind an association the entity does
 * not have is null, and the entity still matches another alternative of an OR. A collection is looked up in a further
 * subquery, one for each comparison, so that two comparisons reaching through the same collection are satisfied by two
 * different elements, and one for each collection a selector goes through, inside that of the collection before it,
 * whose elements would otherwise be multiplied.
 * <p>
 * A comparison to an association as a whole, or whose operator is not one of {@link RsqlDialect#DEFAULT}, is
 * evaluated in a subquery of its own once it reaches through something: either may join more than what it reaches
 * through, which must not restrict the other comparisons. So is one to an association of the entity whose mapping
 * ignores a row that is softly deleted, hidden or missing, which counts as none then, and one to an association mapped
 * by an entity sharing the identifier. So is one going from an association to a collection, and to no further one: every
 * entity having that association shares the elements, which are joined there rather than looked up again for each of
 * these entities until a page is full. So is any comparison leading to a collection within an alternative of an OR, or
 * to a softly deleted one, and one asking whether the first collection it leads to is empty.
 * <p>
 * The associations can also be joined on the very root of a query that allows it, as a search or a count does, see
 * {@link #toJoinedPredicate(CriteriaBuilder, CommonAbstractCriteria, Root)}.
 * <p>
 * A filter is immutable and holds nothing of a query, so that it can be built once per expression and applied to
 * any root of the entity it was resolved for:
 * <pre>{@code
 * Node node = RsqlDialect.DEFAULT.parse("origin==Ethiopia;notes.flavour==Citrus");
 * RsqlFilter<Coffee> filter = RsqlFilter.of(node, Coffee.class, entityManager.getMetamodel());
 *
 * CriteriaQuery<Coffee> query = criteriaBuilder.createQuery(Coffee.class);
 * Root<Coffee> root = query.from(Coffee.class);
 * query.where(filter.toPredicate(criteriaBuilder, query, root));
 * }</pre>
 *
 * @param <E> The type of the filtered entity
 */
public final class RsqlFilter<E> {

    /**
     * The number of arguments a query may hold, more than a filter written by hand needs: each of them is a parameter of
     * the statement, of which SQL Server takes 2,100 at most, while Oracle takes seconds to bind 10,000.
     */
    private static final int MAX_ARGUMENTS = 2_000;

    private final Class<E> entityType;

    private final Metamodel metamodel;

    private final ResolvedNode<E> filter;

    private RsqlFilter(Class<E> entityType, Metamodel metamodel, ResolvedNode<E> filter) {
        this.entityType = entityType;
        this.metamodel = metamodel;
        this.filter = filter;
    }

    /**
     * Resolves an RSQL query against the model of an entity, its selectors naming the attributes of that entity.
     *
     * @param <E>        The type of the filtered entity
     * @param rsqlNode   The parsed RSQL query, see {@link RsqlDialect#parse(String)}
     * @param entityType The type of the filtered entity, which the selectors start from
     * @param metamodel  The metamodel the attributes of the selectors are resolved against
     * @return The corresponding filter
     * @throws IllegalArgumentException if the query uses an operator {@link RsqlDialect#DEFAULT} does not hold,
     *                                  names more attributes than it allows, holds more than 2,000 arguments, or
     *                                  names a property the entities cannot be filtered on
     */
    public static <E> RsqlFilter<E> of(Node rsqlNode, Class<E> entityType, Metamodel metamodel) {
        return of(rsqlNode, entityType, metamodel, RsqlDialect.DEFAULT, UnaryOperator.identity());
    }

    /**
     * Resolves an RSQL query against the model of an entity, the selectors being resolved into entity attribute
     * paths beforehand, which is how the public naming of an API is decoupled from the entity one and how the
     * attributes its consumers may filter on are restricted.
     *
     * @param <E>        The type of the filtered entity
     * @param rsqlNode   The parsed RSQL query, see {@link RsqlDialect#parse(String)}
     * @param entityType The type of the filtered entity, which the selectors start from
     * @param metamodel  The metamodel the attributes of the selectors are resolved against
     * @param dialect    The dialect the operators of the query are translated with
     * @param selectors  The resolution of a selector into the entity attribute path it names, dot separated,
     *                   raising an {@link IllegalArgumentException} or returning {@code null}, as the lookup of a
     *                   map of properties does, for a selector no property exposes, or
     *                   {@link UnaryOperator#identity()} to take the selectors as they are sent
     * @return The corresponding filter
     * @throws IllegalArgumentException if the query uses an operator the dialect does not hold, names more
     *                                  attributes than it allows, holds more than 2,000 arguments, or names a
     *                                  property the entities cannot be filtered on
     */
    public static <E> RsqlFilter<E> of(Node rsqlNode, Class<E> entityType, Metamodel metamodel, RsqlDialect dialect, UnaryOperator<String> selectors) {
        ResolvedNode<E> filter = resolve(rsqlNode, entityType, metamodel, dialect, selectors);
        if (filter.attributes() > dialect.maxAttributes()) {
            throw new IllegalArgumentException("Cannot filter with an RSQL query naming %d attributes rather than %d at most, one counting %d times as much for each collection before it"
                    .formatted(filter.attributes(), dialect.maxAttributes(), COLLECTION_FACTOR));
        }
        if (filter.arguments() > MAX_ARGUMENTS) {
            throw new IllegalArgumentException("Cannot filter with an RSQL query holding %d arguments rather than %d at most, one ordering an enumeration counting for each of its constants"
                    .formatted(filter.arguments(), MAX_ARGUMENTS));
        }
        return new RsqlFilter<>(entityType, metamodel, filter);
    }

    /**
     * Resolves every node of an RSQL query, the logical ones being combined here so that the comparisons they
     * combine share a subquery.
     *
     * @param <E>        The type of the filtered entity
     * @param rsqlNode   The parsed RSQL query
     * @param entityType The type of the filtered entity
     * @param metamodel  The metamodel the attributes of the selectors are resolved against
     * @param dialect    The dialect the operators of the query are translated with
     * @param selectors  The resolution of a selector into the entity attribute path it names
     * @return The resolved form of the query
     */
    private static <E> ResolvedNode<E> resolve(Node rsqlNode, Class<E> entityType, Metamodel metamodel, RsqlDialect dialect, UnaryOperator<String> selectors) {
        // Each node is given whether it is part of an alternative of an OR, however deep
        return rsqlNode.accept(new RSQLVisitor<ResolvedNode<E>, Boolean>() {

            @Override
            public ResolvedNode<E> visit(AndNode node, Boolean alternative) {
                return combine(node, CriteriaBuilder::and, alternative);
            }

            @Override
            public ResolvedNode<E> visit(OrNode node, Boolean alternative) {
                return combine(node, CriteriaBuilder::or, true);
            }

            @Override
            public ResolvedNode<E> visit(ComparisonNode node, Boolean alternative) {
                if (node.getSelector().length() > MAX_MESSAGE_LENGTH) {
                    // No property has such a path, and every message naming it, that of a repository included, would repeat it
                    throw PropertyPath.unknown(node.getSelector());
                }
                return compare(node, alternative, entityType, metamodel, dialect, selectors);
            }

            private ResolvedNode<E> combine(LogicalNode node, BiFunction<CriteriaBuilder, Predicate[], Predicate> operator, boolean alternative) {
                List<ResolvedNode<E>> operands = operands(node).map(operand -> operand.accept(this, alternative)).toList();
                List<Filter<E>> joined = operands.stream().map(ResolvedNode::joined).toList();
                List<Filter<E>> nested = new ArrayList<>();
                List<Filter<E>> shared = new ArrayList<>();
                for (ResolvedNode<E> operand : operands) {
                    if (operand.shared()) {
                        shared.add(operand.joined());
                    } else {
                        nested.add(operand.nested());
                    }
                }
                if (!shared.isEmpty()) {
                    // In the place of the first of them, some databases evaluating the conditions in the order they come in
                    int position = (int) operands.stream().takeWhile(operand -> !operand.shared()).count();
                    nested.add(position, inSubquery(entityType, combined(shared, operator)));
                }

                // Oracle joins the subqueries of all the alternatives of an OR at once, but runs them for each row it
                // reads as soon as one of the alternatives is about an association joined next to them
                boolean subquery = operands.stream().anyMatch(ResolvedNode::subquery);
                boolean apart = subquery && node instanceof OrNode;
                List<PropertyPath> joining = operands.stream().map(ResolvedNode::joining).flatMap(List::stream).toList();
                long attributes = operands.stream().mapToLong(ResolvedNode::attributes).sum();
                long arguments = operands.stream().mapToLong(ResolvedNode::arguments).sum();
                return new ResolvedNode<>(combined(apart ? nested : joined, operator), combined(nested, operator), shared.size() == operands.size(), subquery, joining, attributes, arguments);
            }

        }, false);
    }

    /**
     * Gets the nodes a logical one combines, along with those of the logical ones it combines with the same
     * operator, whose parentheses change nothing.
     *
     * @param node The logical node
     * @return The nodes to combine, none of them combining others with that operator
     */
    private static Stream<Node> operands(LogicalNode node) {
        return node.getChildren().stream()
                .flatMap(child -> child instanceof LogicalNode logical && logical.getOperator() == node.getOperator() ? operands(logical) : Stream.of(child));
    }

    /**
     * Combines the predicates of several filters with a logical operator.
     *
     * @param <E>      The type of the filtered entity
     * @param filters  The filters to combine
     * @param operator The operator combining their predicates
     * @return The corresponding filter
     */
    private static <E> Filter<E> combined(List<Filter<E>> filters, BiFunction<CriteriaBuilder, Predicate[], Predicate> operator) {
        return filters.size() == 1 ? filters.get(0) : (criteriaBuilder, query, root, joins) -> operator.apply(criteriaBuilder, filters.stream()
                .map(filter -> filter.toPredicate(criteriaBuilder, query, root, joins))
                .toArray(Predicate[]::new));
    }

    /**
     * Evaluates a filter in a subquery, on a root of its own which that filter is free to join.
     *
     * @param <E>        The type of the filtered entity
     * @param entityType The type of the filtered entity
     * @param filter     The filter to evaluate
     * @return The filter matching the same entities, which joins nothing on the root it is given
     */
    private static <E> Filter<E> inSubquery(Class<E> entityType, Filter<E> filter) {
        return (criteriaBuilder, query, root, joins) -> exists(criteriaBuilder, query, matching -> {
            // Comparing the two roots as entities correlates them on the identifier, whatever it is made of
            Root<E> matched = matching.from(entityType);
            return criteriaBuilder.and(criteriaBuilder.equal(matched, root), filter.toPredicate(criteriaBuilder, matching, matched, new HashMap<>()));
        });
    }

    /**
     * Builds the predicate telling whether a subquery finds anything.
     *
     * @param criteriaBuilder The builder to create the predicate with
     * @param query           The query the subquery belongs to
     * @param condition       The condition of the subquery it is given, on the roots and joins it adds to it
     * @return The corresponding predicate
     */
    private static Predicate exists(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Function<Subquery<Integer>, Predicate> condition) {
        Subquery<Integer> matching = query.subquery(Integer.class);
        return criteriaBuilder.exists(matching.select(criteriaBuilder.literal(1)).where(condition.apply(matching)));
    }

    /**
     * Resolves a single comparison of an RSQL query, looking its operator up and resolving its selector against
     * the model, so that a malformed filter is refused whether or not a query is ever run with it.
     *
     * @param <E>         The type of the filtered entity
     * @param node        The comparison to resolve
     * @param alternative {@code true} if the comparison is part of an alternative of an OR, {@code false} otherwise
     * @param entityType  The type of the filtered entity
     * @param metamodel   The metamodel the attributes of the selector are resolved against
     * @param dialect     The dialect the operator of the comparison is translated with
     * @param selectors   The resolution of a selector into the entity attribute path it names
     * @return The resolved form of the comparison
     * @throws IllegalArgumentException if the dialect does not hold the operator of the comparison, or if its
     *                                  selector names a property the entities cannot be filtered on
     */
    private static <E> ResolvedNode<E> compare(ComparisonNode node, boolean alternative, Class<E> entityType, Metamodel metamodel, RsqlDialect dialect, UnaryOperator<String> selectors) {
        ComparisonPredicate predicate = dialect.predicate(node.getOperator());
        if (predicate == null) {
            throw new IllegalArgumentException("Cannot filter on property %s with unknown operator %s".formatted(node.getSelector(), node.getOperator()));
        }

        PropertyPath resolved = PropertyPath.resolve(metamodel, entityType, node.getSelector(), selectors.apply(node.getSelector()));
        boolean custom = !RsqlDialect.DEFAULT.holds(predicate);
        boolean matchesNull = matchesNull(predicate, node.getArguments());
        // No element of a collection is null, so that a comparison matching what has no value asks for an empty one
        PropertyPath property = resolved.plural() && matchesNull ? resolved.orEmpty() : resolved;
        // The predicate of an application may match what has no value as well
        boolean elementRequired = property.needsElement(metamodel, entityType, matchesNull || custom);
        ResolvedComparison comparison = new ResolvedComparison(node, predicate, dialect, elementRequired);
        // An enumeration is ordered by listing its constants
        boolean listed = property.javaType().isEnum() && orders(predicate);
        int arguments = listed ? property.javaType().getEnumConstants().length : node.getArguments().size();

        Filter<E> filter = (criteriaBuilder, query, root, joins) -> comparison.toPredicate(property, criteriaBuilder, query, root);
        if (!property.joins()) {
            return new ResolvedNode<>(filter, filter, false, false, List.of(), property.attributes(), arguments);
        }
        // The predicate of an application is free to join anything else, and Hibernate joins the row of an association
        // compared as a whole where its foreign key does not tell whether there is one
        boolean free = property.attribute().isAssociation() || custom;
        // Oracle joins the subqueries of all the alternatives of an OR at once, but not one inside another
        boolean shared = !free && property.sharesRoot() && !(alternative && property.leadsToCollection());
        Filter<E> joined = (criteriaBuilder, query, root, joins) -> comparison.toJoinedPredicate(property, criteriaBuilder, query, root, joins);
        // Several collections are looked up one inside the other, rather than joined next to each other
        Filter<E> nested = inSubquery(entityType, free || property.behindCollection() == null ? filter : joined);
        // What it may join costs a database as much as a further collection
        long attributes = free ? property.attributes() * COLLECTION_FACTOR : property.attributes();
        return new ResolvedNode<>(shared ? joined : nested, nested, shared, free || property.leadsToCollection(), List.of(property), attributes, arguments);
    }

    /**
     * Tells whether a comparison matches a property having no value, as the default operators do for the {@code null}
     * literal, and an exclusion of nothing.
     *
     * @param predicate The predicate of the operator
     * @param arguments The arguments of the comparison
     * @return {@code true} if the comparison matches a property having no value, {@code false} otherwise
     */
    private static boolean matchesNull(ComparisonPredicate predicate, List<String> arguments) {
        if (predicate == RsqlDialect.DEFAULT.predicate(RSQLOperators.EQUAL) || predicate == RsqlDialect.DEFAULT.predicate(RSQLOperators.IN)) {
            return arguments.stream().anyMatch(RsqlComparison::isNull);
        }
        return predicate == RsqlDialect.DEFAULT.predicate(RSQLOperators.IS_NULL)
                || (predicate == RsqlDialect.DEFAULT.predicate(RSQLOperators.NOT_IN) && arguments.isEmpty());
    }

    /**
     * Tells whether a comparison orders a property against its argument, as four of the default operators do.
     *
     * @param predicate The predicate of the operator
     * @return {@code true} if the predicate is the one of a default operator ordering a property, {@code false} otherwise
     */
    private static boolean orders(ComparisonPredicate predicate) {
        return Stream.of(RSQLOperators.GREATER_THAN, RSQLOperators.GREATER_THAN_OR_EQUAL, RSQLOperators.LESS_THAN, RSQLOperators.LESS_THAN_OR_EQUAL)
                .anyMatch(operator -> predicate == RsqlDialect.DEFAULT.predicate(operator));
    }

    /**
     * Gets the type of the filtered entity, which the roots a predicate is built on hold.
     *
     * @return The type of the filtered entity
     */
    public Class<E> entityType() {
        return entityType;
    }

    /**
     * Builds the predicate of this filter on the given root, reading the arguments of its comparisons and
     * navigating their properties, which may be called as often as a query applies its criteria. Nothing is joined on
     * that root, so that the predicate can restrict any query, a deletion or one taking a lock included. Hibernate
     * itself still joins an association of the entity compared as a whole where it is mapped by its other side, unless
     * that side shares the identifier.
     * <p>
     * A deletion looking for an element of a collection the deleted entities hold in a table of their own is refused, be
     * it an element collection or an association with a join table: Hibernate empties that table for the matching
     * entities first, and would then find none of them to delete, or others. From its version 7.2 on, it leaves that to
     * the database where {@link org.hibernate.annotations.OnDelete} tells that the foreign key of the table cascades.
     * <p>
     * Only what the query names is noticed: never delete by the negation of this predicate, nor by a formula or an
     * operator of your own reading such a table from another property. An operator of your own comparing the collection
     * itself is refused whatever it looks for.
     *
     * @param criteriaBuilder The builder to create the predicate with
     * @param query           The query or deletion the predicate restricts, which the subquery of a comparison
     *                        reaching through an association or a collection is created from
     * @param root            The root of the filtered entity to build the predicate on
     * @return The corresponding predicate
     * @throws IllegalArgumentException if an argument of the query is no valid value of the property it is
     *                                  compared to, if a comparison is one the persistence provider refuses, or if a
     *                                  deletion would empty a collection the filter looks for an element of
     */
    public Predicate toPredicate(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Root<E> root) {
        requireNoEmptiedCollection(query, root);
        return filter.nested().toPredicate(criteriaBuilder, query, root, Map.of());
    }

    /**
     * Refuses to restrict a deletion which empties a collection this filter reads before it looks for the entities to
     * delete.
     *
     * @param query The query or deletion to restrict, or a subquery of it
     * @param root  The root of the filtered entity
     * @throws IllegalArgumentException if it is such a deletion
     */
    private void requireNoEmptiedCollection(CommonAbstractCriteria query, Root<E> root) {
        CommonAbstractCriteria containing = query;
        while (containing instanceof Subquery<?> subquery) {
            containing = subquery.getContainingQuery();
        }
        if (containing instanceof CriteriaDelete<?> deletion) {
            for (PropertyPath property : filter.joining()) {
                // An entity to delete which matches without any element still does once its own collection is emptied
                boolean emptiable = root == deletion.getRoot() && property.matchesOwnEmpty();
                if (!emptiable && property.readsEmptied(metamodel, entityType, deletion.getRoot().getJavaType())) {
                    throw new IllegalArgumentException("Cannot filter a deletion on property %s: Hibernate would empty its collection before looking for the entities to delete"
                            .formatted(abbreviate(property.selector(), MAX_QUOTED_LENGTH)));
                }
            }
        }
    }

    /**
     * Builds the predicate of this filter on a root it is free to join, which matches the very entities
     * {@link #toPredicate(CriteriaBuilder, CommonAbstractCriteria, Root) the other one} does: the associations its
     * comparisons reach through are left joined on that root, once each, rather than in a subquery reading the
     * entity again. A collection is still looked up in a subquery, so that no entity is repeated, and next to such an
     * alternative of an OR, the associations of the other ones are joined in a subquery as well. Negated, it leaves out
     * an entity whose property is null, as behind an association it does not have, which the other one then matches.
     * <p>
     * Only a query selecting or counting entities can be restricted with it. An update or a deletion joins nothing in
     * JPA, and Hibernate may lock the entities of a query holding an outer join in a further statement, which does not
     * check again that they match.
     *
     * @param criteriaBuilder The builder to create the predicate with
     * @param query           The query the predicate restricts, which takes no lock
     * @param root            The root of the filtered entity to build the predicate on
     * @return The corresponding predicate
     * @throws IllegalArgumentException if an argument of the query is no valid value of the property it is
     *                                  compared to, if a comparison is one the persistence provider refuses, or if a
     *                                  deletion the query belongs to would empty a collection the filter looks for an
     *                                  element of
     */
    public Predicate toJoinedPredicate(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Root<E> root) {
        if (root.isCorrelated() || root instanceof JpaTreatedPath<?, ?>) {
            // The subquery of a collection would lose the table or the type of the entity when starting from there
            return toPredicate(criteriaBuilder, query, root);
        }

        requireNoEmptiedCollection(query, root);
        Map<List<?>, Join<?, ?>> joins = new HashMap<>();
        Predicate predicate = filter.joined().toPredicate(criteriaBuilder, query, root, joins);
        // Hibernate would otherwise take such a join for the one fetching its association, and compare the latter as a
        // whole by the row found, which may be missing or hidden, rather than by the foreign key
        joins.values().forEach(join -> join.on(criteriaBuilder.conjunction()));
        return predicate;
    }

    /**
     * What builds the predicate of a node of an RSQL query on a root.
     *
     * @param <E> The type of the filtered entity
     */
    @FunctionalInterface
    private interface Filter<E> {

        /**
         * Builds the predicate of the node on the given root.
         *
         * @param criteriaBuilder The builder to create the predicate with
         * @param query           The query the predicate restricts
         * @param root            The root of the filtered entity
         * @param joins           The associations left joined on that root so far, by the attributes leading to them
         * @return The corresponding predicate
         */
        Predicate toPredicate(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Root<E> root, Map<List<?>, Join<?, ?>> joins);

    }

    /**
     * The resolved form of a node of an RSQL query, which is evaluated on a root it is free to join, such as the one
     * of a subquery, or on one it has to leave as it is.
     *
     * @param <E>        The type of the filtered entity
     * @param joined     The filter left joining the root it is given
     * @param nested     The filter joining nothing on the root it is given, but in a subquery
     * @param shared     {@code true} if the node needs nothing but a root to join, which it can share with other nodes
     * @param subquery   {@code true} if a comparison of the node is evaluated in a subquery, even on a root to join
     * @param joining    The properties of the node reaching through an association or to a collection
     * @param attributes The number of attributes the node names, see {@link RsqlDialect#withMaxAttributes(int)}
     * @param arguments  The number of arguments the node holds, see {@link RsqlFilter#MAX_ARGUMENTS}
     */
    private record ResolvedNode<E>(Filter<E> joined, Filter<E> nested, boolean shared, boolean subquery, List<PropertyPath> joining, long attributes, long arguments) {

    }

    /**
     * A comparison of an RSQL query along with the predicate of its operator, to build wherever the property it
     * compares is navigated from.
     *
     * @param node            The comparison node
     * @param predicate       The predicate of the operator
     * @param dialect         The dialect the query is translated with
     * @param elementRequired {@code true} if the predicate may match an entity having no element of the collection its
     *                        property is reached through, {@code false} otherwise
     */
    private record ResolvedComparison(ComparisonNode node, ComparisonPredicate predicate, RsqlDialect dialect, boolean elementRequired) {

        /**
         * Builds the predicate of the comparison on a root it shares with others, left joining the associations its
         * property is reached through and looking up a collection in a subquery.
         *
         * @param property        The compared property
         * @param criteriaBuilder The builder to create the predicate with
         * @param query           The query the predicate belongs to
         * @param root            The root of the filtered entity
         * @param joins           The associations left joined on that root so far, by the attributes leading to them
         * @return The corresponding predicate
         * @throws IllegalArgumentException if the persistence provider refuses the comparison
         */
        private Predicate toJoinedPredicate(PropertyPath property, CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Root<?> root, Map<List<?>, Join<?, ?>> joins) {
            From<?, ?> owner = property.joinAssociations(root, joins);
            PropertyPath path = property.behindAssociations();
            return path.joins()
                    ? exists(criteriaBuilder, query, matching -> toElementPredicate(path, criteriaBuilder, matching, correlate(matching, owner)))
                    : toPredicate(path, criteriaBuilder, query, owner);
        }

        /**
         * Builds the predicate of the comparison to the elements of a collection, joining what leads to them. A
         * collection behind another one is looked up in a subquery of the latter: joined next to each other, the
         * elements of the one would multiply those of the other, which a database may all read before it finds none
         * matching.
         *
         * @param path            The path to the compared property, or what is left of it within a subquery
         * @param criteriaBuilder The builder to create the predicate with
         * @param query           The subquery the predicate belongs to
         * @param from            The root or join the path starts from
         * @return The corresponding predicate
         * @throws IllegalArgumentException if the persistence provider refuses the comparison
         */
        private Predicate toElementPredicate(PropertyPath path, CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, From<?, ?> from) {
            PropertyPath behind = path.behindCollection();
            return behind == null
                    ? toPredicate(path, criteriaBuilder, query, from)
                    : exists(criteriaBuilder, query, matching -> toElementPredicate(behind, criteriaBuilder, matching, matching.correlate(path.joinCollection(from))));
        }

        /**
         * Builds the predicate of the comparison, joining what its property is reached through.
         *
         * @param path            The path to the compared property, or what is left of it behind a join
         * @param criteriaBuilder The builder to create the predicate with
         * @param query           The query the predicate belongs to
         * @param from            The root or join the path starts from
         * @return The corresponding predicate
         * @throws IllegalArgumentException if the persistence provider refuses the comparison
         */
        private Predicate toPredicate(PropertyPath path, CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, From<?, ?> from) {
            RsqlComparison comparison = new RsqlComparison(node, path, dialect, criteriaBuilder, query, from);
            try {
                Predicate matching = predicate.toPredicate(comparison);
                return elementRequired ? criteriaBuilder.and(matching, hasElement(comparison)) : matching;
            } catch (PersistenceException e) {
                // What the persistence provider raises for a comparison it cannot build, such as the lowering of a
                // string it does not hold as text, a large object or a number behind a converter, whatever the
                // argument: nothing here has reached the database yet, so that a refusal can only be the filter
                throw comparison.unsupported(e);
            }
        }

        /**
         * Builds the predicate telling whether the compared property is read from an element of the last collection it is
         * reached through, rather than from none where Hibernate left joins that collection.
         *
         * @param comparison The comparison to the property
         * @return The corresponding predicate
         */
        private static Predicate hasElement(RsqlComparison comparison) {
            Path<?> path = comparison.parent();
            while (!(path instanceof PluralJoin<?, ?, ?> element)) {
                path = path.getParentPath();
            }
            return isPresent(comparison.criteriaBuilder(), comparison.query(), element);
        }

        /**
         * Builds the predicate telling whether a left joined element exists. An entity is looked up, a join table still
         * holding the key of a deleted one, and treated as what it is, since Hibernate otherwise takes its identifier for
         * what the join table refers to, which may be another unique column.
         *
         * @param <T>             The type of the element
         * @param criteriaBuilder The builder to create the predicate with
         * @param query           The query the predicate belongs to
         * @param join            The join of the element
         * @return The corresponding predicate
         */
        private static <T> Predicate isPresent(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, PluralJoin<?, ?, T> join) {
            // Treated as a path, Hibernate taking any join it is asked to treat for the one of an association
            Path<T> element = join;
            return join.getModel().getElementType() instanceof EntityType<T> type
                    ? exists(criteriaBuilder, query, matching -> criteriaBuilder.equal(matching.from(type), criteriaBuilder.treat(element, type.getJavaType())))
                    // Negated within a conjunction, since Hibernate otherwise asks each column of an embeddable for a value
                    : criteriaBuilder.not(criteriaBuilder.and(criteriaBuilder.isNull(element)));
        }

        private static From<?, ?> correlate(Subquery<?> subquery, From<?, ?> from) {
            return from instanceof Root<?> root ? subquery.correlate(root) : subquery.correlate((Join<?, ?>) from);
        }

    }

}
