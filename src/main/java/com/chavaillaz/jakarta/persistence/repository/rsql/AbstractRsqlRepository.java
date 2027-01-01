package com.chavaillaz.jakarta.persistence.repository.rsql;

import static org.apache.commons.lang3.StringUtils.isBlank;

import jakarta.persistence.EntityManager;

import cz.jirutka.rsql.parser.RSQLParserException;
import cz.jirutka.rsql.parser.ast.Node;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.persistence.Identifiable;
import com.chavaillaz.jakarta.persistence.repository.AbstractRepository;
import com.chavaillaz.jakarta.persistence.repository.Criteria;
import com.chavaillaz.jakarta.persistence.repository.Cursor;
import com.chavaillaz.jakarta.persistence.repository.CursorResult;
import com.chavaillaz.jakarta.persistence.repository.Pageable;
import com.chavaillaz.jakarta.persistence.repository.PaginationResult;
import com.chavaillaz.jakarta.persistence.rsql.RsqlDialect;

/**
 * Base implementation of the {@link RsqlRepository} contract, adding dynamic RSQL filtering on top of the
 * {@link AbstractRepository} collaborators.
 * <p>
 * An RSQL query is translated into {@link Criteria}, which the queries of the repository apply like any other, so
 * that the RSQL selectors, the ordering and the searchable properties of the repository stay in a single place.
 *
 * @param <E> The type of the managed entity
 * @param <I> The type of the entity identifier
 */
public abstract class AbstractRsqlRepository<E extends Identifiable<I>, I> extends AbstractRepository<E, I> implements RsqlRepository<E, I> {

    /**
     * Creates a repository.
     *
     * @param entityManager The entity manager the repository operates on
     * @param entityType    The type of the managed entity
     */
    protected AbstractRsqlRepository(EntityManager entityManager, Class<E> entityType) {
        super(entityManager, entityType);
    }

    /**
     * Gets the RSQL support of the managed entity, translating the RSQL queries into criteria, shared by every
     * repository over that entity.
     *
     * @return The RSQL support of the managed entity
     */
    protected RsqlQueries<E> rsqlQueries() {
        return RsqlQueries.of(entityType);
    }

    /**
     * Gets the RSQL the API consumers of this repository write their filters in: the comparison operators the
     * queries may use, the predicate each of them builds, how the arguments of a comparison are read and how many
     * attributes a query may name, {@link RsqlDialect#DEFAULT} by default.
     * <p>
     * Override to support an operator or an argument type of its own, or to allow another number of attributes,
     * holding the dialect in a constant since it is immutable:
     * <pre>{@code
     * @Override
     * protected RsqlDialect rsqlDialect() {
     *     return DIALECT;
     * }
     * }</pre>
     *
     * @return The dialect the queries are parsed and translated with
     */
    protected RsqlDialect rsqlDialect() {
        return RsqlDialect.DEFAULT;
    }

    @Override
    public PaginationResult<E> search(@Nullable String rsql, Pageable pageable) {
        if (isBlank(rsql)) {
            return findAll(pageable);
        }
        return queries().search(context(), null, toJoinedCriteria(parse(rsql)), pageable);
    }

    @Override
    public CursorResult<E> search(@Nullable String rsql, Cursor cursor) {
        if (isBlank(rsql)) {
            return findAll(cursor);
        }
        return queries().scroll(context(), null, toJoinedCriteria(parse(rsql)), cursor);
    }

    @Override
    public long count(@Nullable String rsql) {
        if (isBlank(rsql)) {
            return count();
        }
        return count(parse(rsql));
    }

    /**
     * Counts the entities matching the given RSQL query, without any pagination applied.
     *
     * @param rsqlNode The parsed RSQL query
     * @return The total number of matching entities
     * @throws IllegalArgumentException if the query is one the entities cannot be filtered with
     */
    protected long count(Node rsqlNode) {
        return queries().count(context(), null, toJoinedCriteria(rsqlNode));
    }

    /**
     * Translates an RSQL query into criteria for a search, a cursor or a count, which a repository method can combine
     * with a restriction or criteria of its own, such as {@code search(restriction, toSearchCriteria(rsql), pageable)}.
     * They join the associations of the query, as {@link #search(String, Pageable)} does.
     * <p>
     * Use {@link #toCriteria(Node)} instead for a deletion, which cannot be joined and would delete every entity for a
     * blank query, and for a query taking a lock: Hibernate may lock the entities of a joined one in a further
     * statement, which does not check again that they match.
     *
     * @param rsql The RSQL query, {@code null} or blank to match every entity
     * @return The corresponding criteria
     * @throws RSQLParserException      if the query is not valid RSQL, or uses an operator the dialect does not hold
     * @throws IllegalArgumentException if the query is one the entities cannot be filtered with
     */
    protected Criteria<E> toSearchCriteria(@Nullable String rsql) {
        if (isBlank(rsql)) {
            return (criteriaBuilder, query, root) -> criteriaBuilder.conjunction();
        }
        return toJoinedCriteria(parse(rsql));
    }

    /**
     * Translates an RSQL query for a search or a count of this repository, which selects or counts nothing but the
     * matching entities without any lock, so that the associations of the query are joined on it.
     *
     * @param rsqlNode The parsed RSQL query
     * @return The corresponding criteria, the ones of a repository translating the query itself as they are
     */
    private Criteria<E> toJoinedCriteria(Node rsqlNode) {
        Criteria<E> criteria = toCriteria(rsqlNode);
        return criteria instanceof RsqlCriteria<E> rsqlCriteria ? rsqlCriteria.joined() : criteria;
    }

    /**
     * Parses an RSQL query into the nodes {@link #toCriteria(Node)} translates, with the
     * {@link RsqlDialect#parse(String) dialect of the repository}, which refuses a query of more than 500,000
     * characters, or nesting its parentheses deeper than {@link RsqlDialect#MAX_NESTING_DEPTH} levels, before the
     * parser reads it.
     * <p>
     * Parse the queries sent by the API consumers with this method rather than with the
     * {@link RsqlDialect#parser() parser} itself, whose stack a few kilobytes of parentheses are enough to
     * overflow.
     *
     * @param rsql The RSQL query to parse
     * @return The corresponding nodes
     * @throws RSQLParserException      if the query is not valid RSQL, or uses an operator the dialect does not hold
     * @throws IllegalArgumentException if the query is too long or nests its parentheses too deeply
     */
    protected Node parse(String rsql) {
        return rsqlDialect().parse(rsql);
    }

    /**
     * Translates an RSQL query into criteria, which a repository method can also combine with a restriction or
     * criteria of its own, such as {@code deleteAll(restriction, toCriteria(parse(rsql)))}.
     * <p>
     * The criteria join nothing on the query they restrict, which can therefore take a lock or delete the entities.
     * A search or a count does neither: {@link #toSearchCriteria(String)} joins the associations of the query instead.
     * <p>
     * They refuse to restrict a deletion looking for an element of a collection the entity holds in a table of its own,
     * be it an element collection or an association with a join table: Hibernate empties that table for the matching
     * entities first, and would then find none of them to delete. Delete what {@link #search(String)} finds instead.
     *
     * @param rsqlNode The parsed RSQL query
     * @return The corresponding criteria
     * @throws IllegalArgumentException if the query refers to a property that is neither searchable nor one the
     *                                  entities can be filtered on, uses an operator the dialect does not hold,
     *                                  names more attributes than it allows, or holds more than 2,000 arguments
     * @see RsqlQueries#toCriteria(com.chavaillaz.jakarta.persistence.repository.RepositoryContext, Node, RsqlDialect)
     */
    protected Criteria<E> toCriteria(Node rsqlNode) {
        return rsqlQueries().toCriteria(context(), rsqlNode, rsqlDialect());
    }

}
