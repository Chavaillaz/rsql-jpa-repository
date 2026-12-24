package com.chavaillaz.jakarta.persistence.repository.rsql;

import jakarta.persistence.criteria.CommonAbstractCriteria;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;

import com.chavaillaz.jakarta.persistence.repository.Criteria;
import com.chavaillaz.jakarta.persistence.rsql.RsqlFilter;

/**
 * Criteria of an RSQL query, which join nothing on the query they are applied to, so that they can be combined with
 * anything, applied to a deletion or to a query taking a lock.
 *
 * @param <E>    The type of the managed entity
 * @param filter The filter the query was resolved into
 */
record RsqlCriteria<E>(RsqlFilter<E> filter) implements Criteria<E> {

    @Override
    public Predicate toPredicate(CriteriaBuilder criteriaBuilder, CommonAbstractCriteria query, Root<E> root) {
        return filter.toPredicate(criteriaBuilder, query, root);
    }

    /**
     * Gets the criteria matching the same entities for a query which selects or counts them without any lock, on
     * which the associations of the filter are joined.
     *
     * @return The corresponding criteria
     */
    Criteria<E> joined() {
        return filter::toJoinedPredicate;
    }

}
