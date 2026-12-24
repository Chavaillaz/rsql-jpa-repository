package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.FetchType.LAZY;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import java.util.ArrayList;
import java.util.List;

import org.hibernate.annotations.SoftDelete;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;

/**
 * Filters entities mapped in ways the coffees are not, which Hibernate translates differently: some of their rows are
 * softly deleted.
 */
@DisplayName("RsqlFilter on other mappings")
class RsqlFilterMappingTest extends HibernateTest {

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(Crate.class, Inspection.class);
    }

    private static Crate crate(long id) {
        Crate crate = new Crate();
        crate.id = id;
        return crate;
    }

    private static Inspection inspection(long id, Crate crate, @Nullable String grade) {
        Inspection inspection = new Inspection();
        inspection.id = id;
        inspection.crate = crate;
        inspection.grade = grade;
        return inspection;
    }

    /**
     * Selects the crates matching the given query, ordered by identifier.
     */
    private List<Long> ids(String rsql) {
        return inTransaction(entityManager -> {
            RsqlFilter<Crate> filter = RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), Crate.class, entityManager.getMetamodel());
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Crate> query = criteriaBuilder.createQuery(Crate.class);
            Root<Crate> root = query.from(Crate.class);
            query.where(filter.toPredicate(criteriaBuilder, query, root))
                    .orderBy(criteriaBuilder.asc(root.get("id")));
            return entityManager.createQuery(query).getResultStream().map(crate -> crate.id).toList();
        });
    }

    /**
     * Hibernate left joins a softly deleted collection, which it does not support in a subquery starting from an entity
     * of the query.
     */
    @Test
    @DisplayName("means the same behind a softly deleted collection, whatever the comparison is combined with")
    void filtersOnASoftlyDeletedCollection() {
        Crate uninspected = crate(1);
        Crate ungraded = crate(2);
        Crate graded = crate(3);
        Crate forgotten = crate(4);
        persist(uninspected, ungraded, graded, forgotten, inspection(1, ungraded, null), inspection(2, graded, "A"), inspection(3, forgotten, "A"));
        runInTransaction(entityManager -> entityManager.remove(entityManager.find(Inspection.class, 3L)));

        assertThat(ids("inspections.grade==A")).as("the inspection of the last crate was removed").containsExactly(3L);

        List<Long> alone = ids("inspections.grade==null");
        assertThat(alone).contains(2L).doesNotContain(3L);
        assertThat(ids("inspections.grade==null,id==0")).as("next to another alternative").isEqualTo(alone);
        assertThat(ids("inspections.grade==null;inspections.grade==null")).as("next to another condition").isEqualTo(alone);
    }

    @Entity(name = "Crate")
    @Table(name = "crate")
    static class Crate {

        @Id
        private Long id;

        @OneToMany(mappedBy = "crate")
        private List<Inspection> inspections = new ArrayList<>();

    }

    @SoftDelete
    @Entity(name = "Inspection")
    @Table(name = "inspection")
    static class Inspection {

        @Id
        private Long id;

        private @Nullable String grade;

        @ManyToOne(fetch = LAZY)
        private Crate crate;

    }

}
