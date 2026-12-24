package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.ConstraintMode.NO_CONSTRAINT;
import static jakarta.persistence.FetchType.LAZY;
import static jakarta.persistence.InheritanceType.JOINED;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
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
 * softly deleted, or missing where the database does not enforce a foreign key, and they have subtypes.
 */
@DisplayName("RsqlFilter on other mappings")
class RsqlFilterMappingTest extends HibernateTest {

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(Barrel.class, Crate.class, Importer.class, Inspection.class);
    }

    private static Crate crate(long id) {
        return crate(new Crate(), id);
    }

    private static Crate crate(Crate crate, long id) {
        crate.id = id;
        return crate;
    }

    private static Crate crate(long id, Importer importer) {
        Crate crate = crate(id);
        crate.importer = importer;
        return crate;
    }

    private static Importer importer(long id, String name) {
        Importer importer = new Importer();
        importer.id = id;
        importer.name = name;
        return importer;
    }

    private static Inspection inspection(long id, Crate crate, @Nullable String grade) {
        Inspection inspection = new Inspection();
        inspection.id = id;
        inspection.crate = crate;
        inspection.grade = grade;
        return inspection;
    }

    /**
     * Selects the crates matching the given query, the same ones whether or not the filter joins the query.
     */
    private List<Long> ids(String rsql) {
        List<Long> ids = ids(rsql, false);
        assertThat(ids(rsql, true)).as("the crates found by a query to join").isEqualTo(ids);
        return ids;
    }

    private List<Long> ids(String rsql, boolean joined) {
        return inTransaction(entityManager -> {
            RsqlFilter<Crate> filter = RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), Crate.class, entityManager.getMetamodel());
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Crate> query = criteriaBuilder.createQuery(Crate.class);
            Root<Crate> root = query.from(Crate.class);
            query.where(joined ? filter.toJoinedPredicate(criteriaBuilder, query, root) : filter.toPredicate(criteriaBuilder, query, root))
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

    /**
     * Hibernate may take the join of a query for the one fetching its association, and then compares the latter by the
     * row that join found.
     */
    @Test
    @DisplayName("compares an association as a whole by its foreign key, even next to what reaches through it")
    void comparesTheForeignKeyOfAnAssociation() {
        Importer present = importer(1, "Java");
        Importer missing = importer(2, "Mocha");
        persist(present, missing, crate(1), crate(2, present), crate(3, missing));
        runInTransaction(entityManager -> entityManager.remove(entityManager.find(Importer.class, 2L)));

        assertThat(ids("importer==null,importer.name==Java")).containsExactly(1L, 2L);
        assertThat(ids("importer!=null,importer.name==Java")).containsExactly(2L, 3L);
    }

    /**
     * The subquery of a collection cannot start from such a root, where Hibernate forgets the subtype or the table of the
     * crates.
     */
    @Test
    @DisplayName("filters a root treated as a subtype and one correlated in a subquery, neither of which is joined")
    void filtersATreatedOrCorrelatedRoot() {
        Crate crate = crate(1);
        Crate barrel = crate(new Barrel(), 2);
        crate.labels.add("Fragile");
        barrel.labels.add("Fragile");
        persist(crate, barrel, crate(new Barrel(), 3));

        List<Long> treated = inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<Crate> root = query.from(Crate.class);
            query.select(root.get("id"))
                    .where(fragileBarrels(entityManager).toJoinedPredicate(criteriaBuilder, query, criteriaBuilder.treat(root, Barrel.class)));
            return entityManager.createQuery(query).getResultList();
        });
        assertThat(treated).containsExactly(2L);

        List<Long> correlated = inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<Barrel> root = query.from(Barrel.class);
            Subquery<Integer> subquery = query.subquery(Integer.class);
            subquery.select(criteriaBuilder.literal(1))
                    .where(fragileBarrels(entityManager).toJoinedPredicate(criteriaBuilder, subquery, subquery.correlate(root)));
            query.select(root.get("id")).where(criteriaBuilder.exists(subquery));
            return entityManager.createQuery(query).getResultList();
        });
        assertThat(correlated).containsExactly(2L);
    }

    private static RsqlFilter<Barrel> fragileBarrels(EntityManager entityManager) {
        return RsqlFilter.of(RsqlDialect.DEFAULT.parse("labels==Fragile"), Barrel.class, entityManager.getMetamodel());
    }

    @Entity(name = "Crate")
    @Table(name = "crate")
    @Inheritance(strategy = JOINED)
    static class Crate {

        @Id
        private Long id;

        @ElementCollection
        private List<String> labels = new ArrayList<>();

        @ManyToOne(fetch = LAZY)
        @JoinColumn(foreignKey = @ForeignKey(NO_CONSTRAINT))
        private @Nullable Importer importer;

        @OneToMany(mappedBy = "crate")
        private List<Inspection> inspections = new ArrayList<>();

    }

    @Entity(name = "Barrel")
    @Table(name = "barrel")
    static class Barrel extends Crate {

    }

    @Entity(name = "Importer")
    @Table(name = "importer")
    static class Importer {

        @Id
        private Long id;

        private String name;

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
