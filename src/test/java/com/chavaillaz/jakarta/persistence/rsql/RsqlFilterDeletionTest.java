package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.ConstraintMode.NO_CONSTRAINT;
import static jakarta.persistence.InheritanceType.JOINED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.hibernate.annotations.OnDeleteAction.CASCADE;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaDelete;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import cz.jirutka.rsql.parser.ast.Arity;
import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import org.hibernate.Version;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.SoftDelete;
import org.hibernate.annotations.processing.Exclude;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;
import com.chavaillaz.jakarta.persistence.repository.TestDatabase;

/**
 * Deletes entities by the collections they hold. Hibernate empties each one held in a table of its own first, and
 * evaluates the filter again for the next one and for the entities, which it then no longer finds.
 */
@DisplayName("RsqlFilter on a deletion")
class RsqlFilterDeletionTest extends HibernateTest {

    private static final RsqlDialect DIALECT = RsqlDialect.DEFAULT.withOperator(new ComparisonOperator("=missing=", Arity.nary(0)),
            comparison -> comparison.criteriaBuilder().isNull(comparison.path()));

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(Barrel.class, Brand.class, Crate.class, CreditNote.class, Importer.class, Invoice.class, License.class, Permit.class, Region.class);
    }

    @ParameterizedTest(name = "{0} by {1}{2}")
    @CsvSource(delimiter = '|', value = {
            "Importer   | brands                   | !=Java",
            "Importer   | brands                   | =missing=",
            "Importer   | regions.id               | ==1",
            "Importer   | regions.importers.brands | ==null",
            "Importer   | registered.name          | ==Java",
            "Importer   | flagship.name            | ==Java",
            "Region     | importers.id             | ==1",
            "Region     | parent.neighbours.id     | ==1",
            "Invoice    | cancellation.reasons     | ==Broken",
            "Invoice    | cancellation.remarks     | ==null",
            "CreditNote | remarks                  | ==Late",
    })
    @DisplayName("refuses one by an element of a collection it empties first, whatever holds it and leads to it")
    void refusesADeletionByAnElement(String entity, String property, String comparison) {
        Class<?> entityType = sessionFactory.getMetamodel().entity(entity).getJavaType();

        assertThatIllegalArgumentException()
                .isThrownBy(() -> delete(entityType, property + comparison))
                .withMessageStartingWith("Cannot filter a deletion on property " + property + ":");
    }

    @Test
    @DisplayName("deletes by an element of a collection held by other entities, or by a foreign key of its elements")
    void deletesByAnElement() {
        Importer importer = numbered(new Importer(), 1);
        Invoice invoice = numbered(new Invoice(), 1);
        importer.brands.add("Java");
        invoice.importer = importer;
        persist(importer, invoice, numbered(new Importer(), 2), numbered(new Invoice(), 2));

        assertThat(delete(Invoice.class, "importer.brands==Java;id==2")).isZero();
        assertThat(delete(Importer.class, "invoices.id==1")).isEqualTo(1);
        assertThat(ids(Importer.class)).containsExactly(2L);
    }

    @Test
    @DisplayName("deletes by an element of a collection whose rows the database deletes along with the entity")
    void deletesByAnElementLeftToTheDatabase() {
        assumeThat(Version.getVersionString()).as("a version leaving them to the database").doesNotStartWith("7.0.").doesNotStartWith("7.1.");
        Importer importer = numbered(new Importer(), 1);
        importer.labels.add("Closed");
        persist(importer, numbered(new Importer(), 2));

        assertThat(delete(Importer.class, "labels==Closed")).isEqualTo(1);
        assertThat(ids(Importer.class)).containsExactly(2L);
    }

    @Test
    @DisplayName("deletes by an element of any collection what Hibernate lists first, as it may for entities held in several tables")
    void deletesFromSeveralTables() {
        Permit permit = numbered(new Permit(), 1);
        Crate crate = numbered(new Crate(), 1);
        Crate barrel = numbered(new Barrel(), 2);
        permit.stamps.add("Expired");
        crate.seals.add("Broken");
        barrel.seals.add("Broken");
        persist(permit, numbered(new License(), 2), crate, barrel, numbered(new Barrel(), 3));

        assertThat(delete(Permit.class, "stamps==Expired")).as("the permits, softly deleted").isEqualTo(1);
        assertThat(ids(Permit.class)).containsExactly(2L);
        assertThat(delete(Barrel.class, "seals==Broken")).as("the barrels, of a subclass").isEqualTo(1);
        assertThat(ids(Crate.class)).containsExactly(1L, 3L);

        if ("postgresql".equals(TestDatabase.NAME)) {
            assertThat(delete(Crate.class, "seals==Broken")).as("the crates, listed by the statement itself").isEqualTo(1);
            assertThat(ids(Crate.class)).containsExactly(3L);
        } else {
            assertThatIllegalArgumentException().isThrownBy(() -> delete(Crate.class, "seals==Broken")).withMessageStartingWith("Cannot filter a deletion on property seals:");
        }
    }

    /**
     * Applied to a subquery, a filter tells neither what is deleted nor whether it is what it filters.
     */
    @Test
    @DisplayName("tells what a deletion empties from the entities it deletes, whichever ones a subquery of it filters")
    void deletesByASubquery() {
        Importer importer = numbered(new Importer(), 1);
        Invoice invoice = numbered(new Invoice(), 1);
        invoice.importer = importer;
        invoice.remarks.add("Late");
        persist(importer, invoice, numbered(new Importer(), 2));

        assertThat(deleteOf(Importer.class, "importer", "remarks==Late")).as("the importers hold no remark").isEqualTo(1);
        assertThat(ids(Importer.class)).containsExactly(2L);
        assertThatIllegalArgumentException()
                .as("the invoices cancelled by a credit note, which are left without a remark first where they are one themselves")
                .isThrownBy(() -> deleteOf(CreditNote.class, "cancellation", "remarks==null"))
                .withMessageStartingWith("Cannot filter a deletion on property remarks:");
    }

    /**
     * Deletes the entities matching the given query in a single statement for each table, as a repository does.
     */
    private <E> int delete(Class<E> entityType, String rsql) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaDelete<E> delete = criteriaBuilder.createCriteriaDelete(entityType);
            Root<E> root = delete.from(entityType);
            delete.where(filter(entityManager, entityType, rsql).toPredicate(criteriaBuilder, delete, root));
            return entityManager.createQuery(delete).executeUpdate();
        });
    }

    /**
     * Deletes the entities an association of the invoices matching the given query leads to.
     */
    private <E> int deleteOf(Class<E> entityType, String association, String rsql) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaDelete<E> delete = criteriaBuilder.createCriteriaDelete(entityType);
            Root<E> root = delete.from(entityType);
            Subquery<Long> subquery = delete.subquery(Long.class);
            Root<Invoice> invoice = subquery.from(Invoice.class);
            subquery.select(invoice.get(association).get("id")).where(filter(entityManager, Invoice.class, rsql).toJoinedPredicate(criteriaBuilder, subquery, invoice));
            return entityManager.createQuery(delete.where(root.get("id").in(subquery))).executeUpdate();
        });
    }

    private static <E> RsqlFilter<E> filter(EntityManager entityManager, Class<E> entityType, String rsql) {
        return RsqlFilter.of(DIALECT.parse(rsql), entityType, entityManager.getMetamodel(), DIALECT, UnaryOperator.identity());
    }

    private <E extends Numbered> List<Long> ids(Class<E> entityType) {
        return inTransaction(entityManager -> {
            CriteriaQuery<E> query = entityManager.getCriteriaBuilder().createQuery(entityType);
            query.from(entityType);
            return entityManager.createQuery(query).getResultStream().map(entity -> entity.id).sorted().toList();
        });
    }

    private static <E extends Numbered> E numbered(E entity, long id) {
        entity.id = id;
        return entity;
    }

    @MappedSuperclass
    static class Numbered {

        @Id
        protected Long id;

    }

    /**
     * Has no static metamodel, whose generator warns of an association to a single brand mapped by one of many.
     */
    @Exclude
    @Entity(name = "Importer")
    @Table(name = "importer")
    static class Importer extends Numbered {

        @ElementCollection
        @CollectionTable(name = "brand", joinColumns = @JoinColumn(name = "importer_id"))
        @Column(name = "name")
        private List<String> brands = new ArrayList<>();

        @OneToMany(mappedBy = "importer")
        private List<Brand> registered = new ArrayList<>();

        @OneToOne(mappedBy = "importer")
        private @Nullable Brand flagship;

        @OnDelete(action = CASCADE)
        @ElementCollection
        private List<String> labels = new ArrayList<>();

        @ManyToMany
        private List<Region> regions = new ArrayList<>();

        @OneToMany(mappedBy = "importer")
        private List<Invoice> invoices = new ArrayList<>();

    }

    /**
     * A row of the table the brands of an importer are held in.
     */
    @Entity(name = "Brand")
    @Table(name = "brand")
    static class Brand {

        @Id
        private String name;

        @ManyToOne
        private Importer importer;

    }

    @Entity(name = "Region")
    @Table(name = "region")
    static class Region extends Numbered {

        @ManyToOne
        private @Nullable Region parent;

        @ManyToMany
        private List<Region> neighbours = new ArrayList<>();

        @ManyToMany(mappedBy = "regions")
        private List<Importer> importers = new ArrayList<>();

    }

    /**
     * Held in the same table as the credit notes.
     */
    @Entity(name = "Invoice")
    @Table(name = "invoice")
    static class Invoice extends Numbered {

        @ManyToOne
        @JoinColumn(foreignKey = @ForeignKey(NO_CONSTRAINT))
        private @Nullable Importer importer;

        @ManyToOne
        private @Nullable CreditNote cancellation;

        @ElementCollection
        private List<String> remarks = new ArrayList<>();

    }

    @Entity(name = "CreditNote")
    static class CreditNote extends Invoice {

        @ElementCollection
        private List<String> reasons = new ArrayList<>();

    }

    /**
     * Held in several tables, as the permits are.
     */
    @Entity(name = "Crate")
    @Table(name = "crate")
    @Inheritance(strategy = JOINED)
    static class Crate extends Numbered {

        @ElementCollection
        private List<String> seals = new ArrayList<>();

    }

    @Entity(name = "Barrel")
    @Table(name = "barrel")
    static class Barrel extends Crate {

    }

    @SoftDelete
    @Entity(name = "Permit")
    @Table(name = "permit")
    @Inheritance(strategy = JOINED)
    static class Permit extends Numbered {

        @ElementCollection
        private List<String> stamps = new ArrayList<>();

    }

    @Entity(name = "License")
    @Table(name = "license")
    static class License extends Permit {

    }

}
