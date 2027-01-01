package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.ConstraintMode.NO_CONSTRAINT;
import static jakarta.persistence.EnumType.STRING;
import static jakarta.persistence.FetchType.LAZY;
import static jakarta.persistence.InheritanceType.JOINED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.hibernate.type.SqlTypes.CHAR;
import static org.hibernate.type.SqlTypes.NCHAR;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Converter;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Enumerated;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.Lob;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import jakarta.persistence.metamodel.Metamodel;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import cz.jirutka.rsql.parser.ast.Arity;
import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import org.apache.commons.lang3.StringUtils;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Nationalized;
import org.hibernate.annotations.SQLRestriction;
import org.hibernate.annotations.SoftDelete;
import org.hibernate.annotations.processing.Exclude;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;
import com.chavaillaz.jakarta.persistence.repository.TestDatabase;

/**
 * Filters entities mapped in ways the coffees are not, which Hibernate translates differently: some of their rows are
 * softly deleted, hidden by a restriction, or missing where the database does not enforce a foreign key, they have
 * subtypes, they share generic superclasses and embeddables, and they hold strings in columns of fixed length.
 */
@DisplayName("RsqlFilter on other mappings")
class RsqlFilterMappingTest extends HibernateTest {

    /**
     * A dialect holding an operator of an application, which matches what has no value as some of the default ones do,
     * and reading a carrier from its identifier.
     */
    private static final RsqlDialect DIALECT = RsqlDialect.DEFAULT
            .withOperator(new ComparisonOperator("=missing=", Arity.nary(0)),
                    comparison -> comparison.criteriaBuilder().isNull(comparison.path()))
            .withArgumentType(Carrier.class, id -> carrier(Long.parseLong(id), null));

    private static final Class<?>[] ENTITIES = {Barrel.class, Carrier.class, Crate.class, Declaration.class, Importer.class, Inspection.class, Region.class};

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(ENTITIES);
    }

    private static Crate crate(long id) {
        return crate(new Crate(), id);
    }

    private static Crate crate(long id, String seal, String code) {
        Crate crate = crate(id);
        crate.seal = seal;
        crate.code = code;
        return crate;
    }

    private static Crate marked(long id, String mark) {
        Crate crate = crate(id);
        crate.mark = mark;
        crate.nationalMark = mark;
        crate.sealedMark = mark;
        return crate;
    }

    private static Crate crate(Crate crate, long id) {
        crate.id = id;
        return crate;
    }

    private static Barrel barrel(long id, Weight weight, String wood) {
        Barrel barrel = new Barrel();
        barrel.wood = wood;
        crate(barrel, id).weight = weight;
        return barrel;
    }

    private static Crate crate(long id, Importer importer) {
        Crate crate = crate(id);
        crate.importer = importer;
        return crate;
    }

    private static Crate crate(long id, Weight weight) {
        Crate crate = crate(id);
        crate.weight = weight;
        return crate;
    }

    private static Importer importer(long id, String name) {
        Importer importer = new Importer();
        importer.id = id;
        importer.name = name;
        return importer;
    }

    /**
     * Persists a crate for each of the given names, from an importer having it.
     */
    private void persistCratesOf(String... names) {
        for (int index = 0; index < names.length; index++) {
            Importer importer = importer(index + 1L, names[index]);
            persist(importer, crate(index + 1L, importer));
        }
    }

    private static Inspection inspection(long id, Crate crate, @Nullable String grade) {
        Inspection inspection = new Inspection();
        inspection.id = id;
        inspection.crate = crate;
        inspection.grade = grade;
        inspection.certificate = "C" + id;
        return inspection;
    }

    private static Carrier carrier(long id, @Nullable Integer closedIn) {
        Carrier carrier = new Carrier();
        carrier.id = id;
        carrier.closedIn = closedIn;
        return carrier;
    }

    private static Check check(@Nullable String grade) {
        Check check = new Check();
        check.port = "Genoa";
        check.grade = grade;
        return check;
    }

    private static Declaration declaration(Crate crate) {
        Declaration declaration = new Declaration();
        declaration.crate = crate;
        return declaration;
    }

    private static Crate crate(long id, Region region) {
        Crate crate = crate(id);
        crate.region = region;
        return crate;
    }

    private static Region region(long id, @Nullable Region parent) {
        Region region = new Region();
        region.id = id;
        region.parent = parent;
        return region;
    }

    private static <T> Range<T> range(T first, T last) {
        Range<T> range = new Range<>();
        range.first = first;
        range.last = last;
        return range;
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
            RsqlFilter<Crate> filter = RsqlFilter.of(DIALECT.parse(rsql), Crate.class, entityManager.getMetamodel(), DIALECT, UnaryOperator.identity());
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
     * of the query, and which gives a crate having no element a null to compare. The key in a join table tells nothing
     * then, outliving a deleted element.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"inspections.grade", "sharedInspections.grade", "certifiedInspections.grade", "checks.grade", "batch.inspections.grade", "inspections.crate.importer.name"})
    @DisplayName("means the same behind a softly deleted collection, whatever the comparison is combined with")
    void filtersOnASoftlyDeletedCollection(String property) {
        Importer importer = importer(1, "A");
        Inspection ungraded = inspection(1, crate(2), null);
        Inspection graded = inspection(2, crate(3, importer), "A");
        Inspection removed = inspection(3, crate(4, importer), "A");
        for (Inspection inspection : List.of(ungraded, graded, removed)) {
            inspection.crate.sharedInspections.add(inspection);
            inspection.crate.certifiedInspections.add(inspection);
            inspection.crate.checks.add(check(inspection.grade));
            inspection.crate.batch.add(inspection.crate);
        }
        persist(importer, crate(1), ungraded.crate, graded.crate, removed.crate, ungraded, graded, removed);
        runInTransaction(entityManager -> {
            entityManager.find(Crate.class, 4L).checks.clear();
            entityManager.remove(entityManager.find(Inspection.class, 3L));
        });

        assertThat(ids(property + "==A")).as("the element of the last crate was removed").containsExactly(3L);
        assertThat(ids(property + "==null")).as("the first crate has no element, and the last one no more").containsExactly(2L);
        assertThat(ids(property + "==null,id==0")).as("next to another alternative").containsExactly(2L);
        assertThat(ids("%1$s==null;%1$s==null".formatted(property))).as("next to another condition").containsExactly(2L);
        assertThat(ids(property + "=in=(A,null)")).containsExactly(2L, 3L);
        assertThat(ids(property + "=out=()")).containsExactly(2L, 3L);
        assertThat(ids(property + "=missing=")).as("with an operator of an application").containsExactly(2L);
    }

    @Test
    @DisplayName("does not find a softly deleted element by its key, which a join table still holds")
    void comparesTheKeyOfASoftlyDeletedElement() {
        Inspection kept = inspection(1, crate(1), "A");
        Inspection removed = inspection(2, crate(2), "A");
        for (Inspection inspection : List.of(kept, removed)) {
            inspection.crate.sharedInspections.add(inspection);
            inspection.crate.certifiedInspections.add(inspection);
        }
        persist(kept.crate, removed.crate, kept, removed);
        runInTransaction(entityManager -> entityManager.remove(entityManager.find(Inspection.class, 2L)));

        assertThat(ids("sharedInspections.id==1")).containsExactly(1L);
        assertThat(ids("sharedInspections.id==2")).isEmpty();
        assertThat(ids("sharedInspections.id!=1")).isEmpty();
        assertThat(ids("sharedInspections.id!=null")).containsExactly(1L);
        assertThat(ids("certifiedInspections.certificate==C2")).as("held by another column than the identifier").isEmpty();
        assertThat(ids("certifiedInspections.certificate!=null")).containsExactly(1L);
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
        assertThat(ids("importer.name==null")).as("what a missing importer had being read as null").containsExactly(1L, 3L);
    }

    /**
     * Hibernate reads the row of such an association rather than its foreign key, and left joins it only where it fetches
     * it as well: a count, or another alternative, would lose the crates having none.
     */
    @Test
    @DisplayName("compares an association whose row was softly deleted as one that is not set")
    void comparesASoftlyDeletedAssociation() {
        Crate uninspected = crate(1);
        Crate graded = crate(2);
        Crate forgotten = crate(3);
        graded.lastInspection = inspection(1, graded, "A");
        forgotten.lastInspection = inspection(2, forgotten, "A");
        persist(uninspected, graded, forgotten, graded.lastInspection, forgotten.lastInspection);
        runInTransaction(entityManager -> entityManager.remove(entityManager.find(Inspection.class, 2L)));

        assertThat(ids("lastInspection==null")).containsExactly(1L, 3L);
        assertThat(count("lastInspection==null")).isEqualTo(2);
        assertThat(count("lastInspection!=null,id==1")).isEqualTo(2);
        assertThat(count("lastInspection.grade==null")).as("what is behind it being null as well").isEqualTo(2);
    }

    @Test
    @DisplayName("compares an association whose row a restriction hides as one that is not set")
    void comparesAHiddenAssociation() {
        Crate waiting = crate(1);
        Crate shipped = crate(2);
        Crate abandoned = crate(3);
        shipped.carrier = carrier(1, null);
        abandoned.carrier = carrier(2, 1998);
        persist(shipped.carrier, abandoned.carrier, waiting, shipped, abandoned);

        assertThat(ids("carrier==null")).containsExactly(1L, 3L);
        assertThat(ids("carrier=notnull=")).containsExactly(2L);
        assertThat(count("carrier!=null,id==1")).isEqualTo(2);
        assertThat(ids("carrier=in=(null,1)")).as("next to one that is set").containsExactly(1L, 2L, 3L);
    }

    /**
     * Hibernate inner joins such an association, where it left joins any other its other side maps.
     */
    @Test
    @DisplayName("compares an association mapped by an entity sharing the identifier as any other")
    void comparesAnAssociationSharingTheIdentifier() {
        Crate declared = crate(1);
        persist(declared, crate(2), declaration(declared));

        assertThat(ids("declaration==null")).containsExactly(2L);
        assertThat(ids("declaration!=null")).containsExactly(1L);
        assertThat(ids("declaration!=null,id==2")).as("next to another alternative").containsExactly(1L, 2L);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"importer=gt=null", "seals=le=null"})
    @DisplayName("refuses to order an association or an embeddable, even one of a class ordering its instances")
    void refusesToOrderAComparableAssociation(String rsql) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ids(rsql))
                .withMessageMatching("Cannot filter on property (importer with =gt=|seals with =le=)");
    }

    @Test
    @DisplayName("orders an embeddable of a single attribute by the column holding it")
    void ordersAnEmbeddableOfASingleAttribute() {
        Crate light = crate(1);
        light.tare = new Tare(5);
        Crate heavy = crate(2);
        heavy.tare = new Tare(10);
        persist(light, heavy, crate(3));

        assertThat(ids("tare=gt=5")).containsExactly(2L);
        assertThat(ids("tare=le=5")).containsExactly(1L);
        assertThat(ids("tare=ge=null")).isEmpty();
    }

    /**
     * Counts the crates matching the given query, as many whichever metamodel the filter was resolved with.
     */
    private long count(String rsql) {
        long count = count(rsql, EntityManager::getMetamodel);
        assertThat(count(rsql, entityManager -> entityManager.getEntityManagerFactory().getMetamodel())).as("the crates found with the metamodel of the factory").isEqualTo(count);
        return count;
    }

    private long count(String rsql, Function<EntityManager, Metamodel> metamodel) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<Crate> root = query.from(Crate.class);
            query.select(criteriaBuilder.count(root))
                    .where(RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), Crate.class, metamodel.apply(entityManager)).toJoinedPredicate(criteriaBuilder, query, root));
            return entityManager.createQuery(query).getSingleResult();
        });
    }

    @Test
    @DisplayName("asks with a null whether a map is empty, as one behind an association that is not set is")
    void comparesAMapToNull() {
        Importer limited = importer(1, "Java");
        limited.quotas.put("Arabica", 10);
        Importer unlimited = importer(2, "Mocha");
        Crate limitless = crate(1);
        Crate inspected = crate(2, limited);
        persist(limited, unlimited, limitless, inspected, crate(3, unlimited), inspection(1, limitless, null), inspection(2, inspected, null));

        assertThat(ids("importer.quotas==null")).containsExactly(1L, 3L);
        assertThat(ids("importer.quotas!=null")).containsExactly(2L);
        assertThat(ids("inspections.crate.importer.quotas==null")).as("behind a collection an element of which has to exist").containsExactly(1L);
    }

    /**
     * Hibernate does not support the left join an empty collection is found with in a subquery starting from an entity
     * of the query, and finds nothing instead where an embeddable holds the collection.
     */
    @Test
    @DisplayName("asks with a null whether a collection of an embeddable is empty")
    void comparesACollectionOfAnEmbeddableToNull() {
        Crate fragile = crate(1);
        fragile.handling.precautions.add("Fragile");
        persist(fragile, crate(2));

        assertThat(ids("handling.precautions==null")).containsExactly(2L);
        assertThat(ids("handling.precautions=in=(Fragile,null)")).containsExactly(1L, 2L);
    }

    /**
     * Java lowers the sigma ending a word, and a dotted capital I, otherwise than most databases do.
     */
    @Test
    @DisplayName("matches a string whatever its case, with the letters a database lowers its own way")
    void matchesWhateverTheCase() {
        persistCratesOf("ΚΑΦΕΣ", "Καφές", "İstanbul");

        assertThat(ids("importer.name==ΚΑΦΕΣ")).as("the very text it holds").containsExactly(1L);
        assertThat(ids("importer.name!=ΚΑΦΕΣ")).containsExactly(2L, 3L);
        assertThat(ids("importer.name==ΚΑΦΈΣ")).as("the sigma the database lowers as within a word").containsExactly(2L);
        assertThat(ids("importer.name==İstan*")).containsExactly(3L);
    }

    /**
     * The spaces a column of fixed length adds to its values are none of what they hold, whether or not the database
     * ignores them when it compares two texts, and none of a value holding nothing else.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mark", "nationalMark"})
    @DisplayName("compares a string held in a column of fixed length without the spaces padding it")
    void comparesAPaddedString(String property) {
        persist(marked(1, "AB"), marked(2, "A B"), marked(3, "ABCDE"), marked(4, " "), crate(5));

        assertThat(ids(property + "==ab")).containsExactly(1L);
        assertThat(ids(property + "!=ab")).as("a value holding nothing but spaces being one").containsExactly(2L, 3L, 4L);
        assertThat(ids(property + "=='AB  '")).as("whatever spaces end the argument").containsExactly(1L);
        assertThat(ids(property + "==*b")).as("a pattern matching the end of the value").containsExactly(1L, 2L);
        assertThat(ids(property + "=='A *'")).as("or a space within it").containsExactly(2L);
        assertThat(ids(property + "==' '")).containsExactly(4L);
        assertThat(ids(property + "==*")).containsExactly(1L, 2L, 3L, 4L);
        assertThat(ids(property + "=in=(AB,ABCDE)")).containsExactly(1L, 3L);
        assertThat(ids(property + "=out=('AB ',ABCDE)")).containsExactly(2L, 4L);
        assertThat(ids(property + "=in=(' ',null)")).containsExactly(4L, 5L);
    }

    @Test
    @DisplayName("compares the text an attribute converter stores in a column of fixed length without the spaces padding it")
    void comparesAPaddedConvertedString() {
        persist(marked(1, "AB"), marked(2, "ABCD"), marked(3, ""), crate(4));

        assertThat(ids("sealedMark==AB")).containsExactly(1L);
        assertThat(ids("sealedMark!=AB")).containsExactly(2L, 3L);
        assertThat(ids("sealedMark==''")).as("an empty string being stored as another text as well").containsExactly(3L);
        assertThat(ids("sealedMark=in=(AB,'')")).containsExactly(1L, 3L);
        assertThat(ids("sealedMark=out=(AB,'')")).containsExactly(2L);
    }

    @Test
    @DisplayName("casts a text for a column of fixed length of Oracle, which ignores the padding next to such a text only")
    void castsATextForOracle() {
        String tooLong = "x".repeat(501);

        assertThat(heldByOracle("bind", "mark=holds=AB;nationalMark=holds=AB;sealedMark=holds=AB;mark=holds=''"))
                .hasSize(4)
                .hasOnlyElementsOfType(Expression.class);
        assertThat(heldByOracle("bind", "mark=holds=" + tooLong + ";mark=holds=null;code=holds=AB"))
                .as("a text longer than such a one, none at all, and one for another column")
                .containsExactly(tooLong, null, "AB");
        assertThat(heldByOracle("inline", "mark=holds=AB;nationalMark=holds=AB;sealedMark=holds=AB"))
                .as("a text written into the statement, which has a fixed length already")
                .containsExactly("AB", "AB", "AB");
    }

    /**
     * Gets what Oracle would compare the columns of a crate to, without connecting to one.
     *
     * @param mode How Hibernate hands the values over, {@code bind} or {@code inline}
     * @param rsql The comparisons to translate, with the operator {@code =holds=}
     * @return The value of each comparison, or the expression casting it
     */
    private static List<@Nullable Object> heldByOracle(String mode, String rsql) {
        List<@Nullable Object> held = new ArrayList<>();
        RsqlDialect dialect = RsqlDialect.DEFAULT.withOperator(new ComparisonOperator("=holds=", Arity.nary(1)), comparison -> {
            held.add(comparison.held(comparison.value()));
            return comparison.criteriaBuilder().conjunction();
        });

        Map<String, String> settings = Map.of("hibernate.dialect", "org.hibernate.dialect.OracleDialect", "hibernate.criteria.value_handling_mode", mode);
        try (SessionFactory factory = sessionFactoryOf(settings, ENTITIES)) {
            CriteriaBuilder criteriaBuilder = factory.getCriteriaBuilder();
            CriteriaQuery<Crate> query = criteriaBuilder.createQuery(Crate.class);
            RsqlFilter.of(dialect.parse(rsql), Crate.class, factory.getMetamodel(), dialect, UnaryOperator.identity())
                    .toPredicate(criteriaBuilder, query, query.from(Crate.class));
        }
        return held;
    }

    /**
     * Oracle is sent two bytes for each character of such a text, where a letter of ASCII takes one otherwise.
     */
    @Test
    @DisplayName("refuses a national text of more bytes than Oracle compares")
    void refusesALongNationalText() {
        try (SessionFactory factory = sessionFactoryOf("org.hibernate.dialect.OracleDialect", Importer.class)) {
            CriteriaBuilder criteriaBuilder = factory.getCriteriaBuilder();
            CriteriaQuery<Importer> query = criteriaBuilder.createQuery(Importer.class);
            RsqlFilter<Importer> filter = RsqlFilter.of(RsqlDialect.DEFAULT.parse("name=gt=" + "x".repeat(16_384)), Importer.class, factory.getMetamodel());

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> filter.toPredicate(criteriaBuilder, query, query.from(Importer.class)))
                    .withMessageEndingWith("which the property cannot hold");
        }
    }

    @Test
    @DisplayName("compares exactly a string an attribute converter stores as another text, refusing a pattern on it")
    void comparesAStringStoredAsAnother() {
        persist(crate(1, "a_1", "ab12"), crate(2, "ab1", "ab13"), crate(3));

        assertThat(ids("seal==a_1")).containsExactly(1L);
        assertThat(ids("seal!=a_1")).containsExactly(2L);
        assertThat(ids("seal==*")).as("what any text matches, whatever it is stored as").containsExactly(1L, 2L);
        assertThatIllegalArgumentException().isThrownBy(() -> ids("seal==ab*")).withMessage("Cannot filter on property seal with ==");
        assertThat(ids("code==ab12")).containsExactly(1L);
        assertThat(ids("code==ab*")).as("a text stored in another case and padded still matches a pattern").containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("refuses to compare a large object an attribute converter fills to anything but null, as any other")
    void refusesALargeObjectStoredAsAnother() {
        Crate crate = crate(1);
        crate.manifest = "Geisha";
        persist(crate, crate(2));

        assertThatIllegalArgumentException()
                .isThrownBy(() -> ids("manifest==Geisha"))
                .withMessage("Cannot filter on property manifest with ==");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ids("manifest!=Geisha"))
                .withMessage("Cannot filter on property manifest with !=");
        assertThat(ids("manifest==null")).containsExactly(2L);
    }

    @Test
    @DisplayName("compares a list an attribute converter stores in a single column to null only")
    void comparesAListHeldInAColumn() {
        Crate stamped = crate(1);
        stamped.stamps = List.of("Mombasa", "Trieste");
        persist(stamped, crate(2));

        assertThat(ids("stamps==null")).containsExactly(2L);
        assertThat(ids("stamps!=null")).containsExactly(1L);
        assertThat(ids("stamps=in=(null)")).containsExactly(2L);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ids("stamps==Mombasa"))
                .withMessage("Cannot filter on property stamps with argument 'Mombasa', not a valid List");
    }

    /**
     * The metamodel of JPA reports such an attribute as an {@link Object}, which no argument is read as.
     */
    @Test
    @DisplayName("reads an attribute declared by a type parameter as the type the entity sets for it, at any depth")
    void filtersOnGenericAttributes() {
        Region ethiopia = region(1, null);
        Region sidamo = region(2, ethiopia);
        Region yirgacheffe = region(3, sidamo);
        ethiopia.neighbours.add(sidamo);
        sidamo.neighbours.add(yirgacheffe);
        sidamo.code = "SI";
        yirgacheffe.harvest = range(LocalDate.of(2024, 10, 1), LocalDate.of(2024, 12, 31));
        Crate sealed = crate(1, ethiopia);
        sealed.seals = range("a_1", "a_9");
        persist(ethiopia, sidamo, yirgacheffe, sealed, crate(2, sidamo), crate(3, yirgacheffe));

        assertThat(ids("region.id==1")).containsExactly(1L);
        assertThat(ids("region.id=gt=1")).containsExactly(2L, 3L);
        assertThat(ids("region.parent.parent.id==1")).as("behind an association declared by one as well").containsExactly(3L);
        assertThat(ids("region.neighbours.neighbours.id=in=(3)")).as("or a collection").containsExactly(1L);
        assertThatIllegalArgumentException().isThrownBy(() -> ids("region.id==one"))
                .withMessage("Cannot filter on property region.id with argument 'one', not a valid Long");

        assertThat(ids("region.code==SI")).as("which a converter stores as another text").containsExactly(2L);
        assertThat(ids("region.harvest.first=ge=2024-10-01")).as("of an embeddable").containsExactly(3L);
        assertThat(ids("seals.first==a*")).as("of the same embeddable with another type").containsExactly(1L);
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

    @Test
    @DisplayName("counts the leaves of a joined hierarchy by what they inherit as by what they hold themselves")
    void countsTheLeavesOfAJoinedHierarchy() {
        persist(barrel(1, Weight.HEAVY, "Chestnut"), barrel(2, Weight.LIGHT, "Oak"), barrel(3, Weight.HEAVY, "Pine"), barrel(4, Weight.LIGHT, "Pine"));

        Long barrels = inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<Barrel> root = query.from(Barrel.class);
            query.select(criteriaBuilder.count(root)).where(barrels(entityManager, "(weight==HEAVY,wood==Oak);wood!=Pine").toPredicate(criteriaBuilder, query, root));
            return entityManager.createQuery(query).getSingleResult();
        });
        assertThat(barrels).isEqualTo(2);
    }

    private static RsqlFilter<Barrel> fragileBarrels(EntityManager entityManager) {
        return barrels(entityManager, "labels==Fragile");
    }

    private static RsqlFilter<Barrel> barrels(EntityManager entityManager, String rsql) {
        return RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), Barrel.class, entityManager.getMetamodel());
    }

    /**
     * The column holds the names of the constants, the last of which comes first in the alphabetical order.
     */
    @Test
    @DisplayName("orders the constants of an enumeration as they are declared, whatever the column holds")
    void ordersAnEnumeration() {
        persist(crate(1, Weight.LIGHT), crate(2, Weight.MEDIUM), crate(3, Weight.HEAVY), crate(4));

        assertThat(ids("weight=gt=LIGHT")).containsExactly(2L, 3L);
        assertThat(ids("weight=ge=MEDIUM")).containsExactly(2L, 3L);
        assertThat(ids("weight=lt=MEDIUM")).containsExactly(1L);
        assertThat(ids("weight=le=MEDIUM")).containsExactly(1L, 2L);
        assertThat(ids("weight=gt=HEAVY")).as("nothing comes after the last constant").isEmpty();
        assertThat(ids("weight=ge=null")).as("nor is ordered against a null").isEmpty();
    }

    @Test
    @DisplayName("compares and orders an enumeration held in a column of fixed length without the spaces padding it")
    void comparesAPaddedEnumeration() {
        assumeThat(TestDatabase.NAME).as("a database whose check constraint ignores the padding").isNotEqualTo("h2");
        for (Weight weight : Weight.values()) {
            Crate crate = crate(weight.ordinal() + 1L);
            crate.paddedWeight = weight;
            persist(crate);
        }

        assertThat(ids("paddedWeight==LIGHT")).containsExactly(1L);
        assertThat(ids("paddedWeight!=LIGHT")).containsExactly(2L, 3L);
        assertThat(ids("paddedWeight=in=(LIGHT,HEAVY)")).containsExactly(1L, 3L);
        assertThat(ids("paddedWeight=gt=LIGHT")).containsExactly(2L, 3L);
        assertThat(ids("paddedWeight=le=LIGHT")).containsExactly(1L);
    }

    enum Weight {
        LIGHT, MEDIUM, HEAVY
    }

    @Entity(name = "Crate")
    @Table(name = "crate")
    @Inheritance(strategy = JOINED)
    static class Crate {

        @Id
        private Long id;

        @Enumerated(STRING)
        private @Nullable Weight weight;

        @ElementCollection
        private List<String> labels = new ArrayList<>();

        @ManyToOne(fetch = LAZY)
        @JoinColumn(foreignKey = @ForeignKey(NO_CONSTRAINT))
        private @Nullable Importer importer;

        @OneToMany(mappedBy = "crate")
        private List<Inspection> inspections = new ArrayList<>();

        @ManyToMany
        private List<Inspection> sharedInspections = new ArrayList<>();

        @ManyToMany
        @JoinTable(name = "crate_certificate", inverseJoinColumns = @JoinColumn(referencedColumnName = "certificate"))
        private List<Inspection> certifiedInspections = new ArrayList<>();

        @SoftDelete
        @ElementCollection
        private List<Check> checks = new ArrayList<>();

        @ManyToMany
        private List<Crate> batch = new ArrayList<>();

        @ManyToOne
        private @Nullable Inspection lastInspection;

        @ManyToOne(fetch = LAZY)
        private @Nullable Carrier carrier;

        @OneToOne(mappedBy = "crate")
        private @Nullable Declaration declaration;

        @Convert(converter = ReversingConverter.class)
        private @Nullable String seal;

        @Column(length = 5)
        @JdbcTypeCode(CHAR)
        private @Nullable String mark;

        @Column(length = 5)
        @JdbcTypeCode(NCHAR)
        private @Nullable String nationalMark;

        @Column(length = 8)
        @JdbcTypeCode(CHAR)
        @Convert(converter = SealingConverter.class)
        private @Nullable String sealedMark;

        @Column(length = 8)
        @Enumerated(STRING)
        @JdbcTypeCode(CHAR)
        private @Nullable Weight paddedWeight;

        @Convert(converter = PaddingConverter.class)
        private @Nullable String code;

        @Lob
        @Convert(converter = ReversingConverter.class)
        private @Nullable String manifest;

        @Convert(converter = JoiningConverter.class)
        private @Nullable List<String> stamps;

        @ManyToOne(fetch = LAZY)
        private @Nullable Region region;

        @Embedded
        private @Nullable Range<String> seals;

        @Embedded
        private @Nullable Tare tare;

        @Embedded
        private Handling handling = new Handling();

    }

    @Entity(name = "Barrel")
    @Table(name = "barrel")
    static class Barrel extends Crate {

        private @Nullable String wood;

    }

    @Entity(name = "Carrier")
    @Table(name = "carrier")
    @SQLRestriction("closed_in is null")
    static class Carrier {

        @Id
        private Long id;

        @Column(name = "closed_in")
        private @Nullable Integer closedIn;

    }

    @Entity(name = "Importer")
    @Table(name = "importer")
    static class Importer implements Comparable<Importer> {

        @Id
        private Long id;

        @Nationalized
        private String name;

        @ElementCollection
        private Map<String, Integer> quotas = new HashMap<>();

        @Override
        public int compareTo(Importer other) {
            return name.compareTo(other.name);
        }

    }

    @SoftDelete
    @Entity(name = "Inspection")
    @Table(name = "inspection")
    static class Inspection {

        @Id
        private Long id;

        private @Nullable String grade;

        @Column(unique = true)
        private String certificate;

        @ManyToOne(fetch = LAZY)
        private Crate crate;

    }

    @Embeddable
    static class Check {

        private String port;

        private @Nullable String grade;

    }

    @Entity(name = "Declaration")
    @Table(name = "declaration")
    static class Declaration {

        @Id
        private Long id;

        @MapsId
        @OneToOne(fetch = LAZY)
        @JoinColumn(name = "id")
        private Crate crate;

    }

    /**
     * What lies within another one of its kind and next to others, such as a region. A static metamodel of it and of what
     * extends it would hold raw types, which the compiler warns about.
     */
    @Exclude
    @MappedSuperclass
    static class Nested<I, C, T> {

        @Id
        protected I id;

        protected @Nullable C code;

        @ManyToOne(fetch = LAZY)
        protected @Nullable T parent;

        @ManyToMany
        protected List<T> neighbours = new ArrayList<>();

    }

    @Exclude
    @Entity(name = "Region")
    @Table(name = "region")
    @Convert(attributeName = "code", converter = ReversingConverter.class)
    static class Region extends Nested<Long, String, Region> {

        @Embedded
        private @Nullable Range<LocalDate> harvest;

    }

    @Exclude
    @Embeddable
    static class Range<T> implements Comparable<Range<T>> {

        private T first;

        private T last;

        @Override
        public int compareTo(Range<T> other) {
            return first.toString().compareTo(other.first.toString());
        }

    }

    @Embeddable
    static class Handling {

        @ElementCollection
        private List<String> precautions = new ArrayList<>();

    }

    @Embeddable
    public record Tare(Integer grams) implements Comparable<Tare> {

        public static Tare valueOf(String argument) {
            return new Tare(Integer.valueOf(argument));
        }

        @Override
        public int compareTo(Tare other) {
            return grams.compareTo(other.grams);
        }

    }

    @Converter
    static class ReversingConverter implements AttributeConverter<String, String> {

        @Override
        public @Nullable String convertToDatabaseColumn(@Nullable String attribute) {
            return attribute == null ? null : "#" + StringUtils.reverse(attribute);
        }

        @Override
        public @Nullable String convertToEntityAttribute(@Nullable String column) {
            return column == null ? null : StringUtils.reverse(column.substring(1));
        }

    }

    @Converter
    static class SealingConverter implements AttributeConverter<String, String> {

        @Override
        public @Nullable String convertToDatabaseColumn(@Nullable String attribute) {
            return attribute == null ? null : attribute + "#";
        }

        @Override
        public @Nullable String convertToEntityAttribute(@Nullable String column) {
            return StringUtils.substringBefore(column, "#");
        }

    }

    @Converter
    static class PaddingConverter implements AttributeConverter<String, String> {

        @Override
        public @Nullable String convertToDatabaseColumn(@Nullable String attribute) {
            return StringUtils.rightPad(StringUtils.upperCase(attribute, Locale.ROOT), 8);
        }

        @Override
        public @Nullable String convertToEntityAttribute(@Nullable String column) {
            return StringUtils.trim(column);
        }

    }

    @Converter
    static class JoiningConverter implements AttributeConverter<List<String>, String> {

        @Override
        public @Nullable String convertToDatabaseColumn(@Nullable List<String> attribute) {
            return attribute == null ? null : String.join(",", attribute);
        }

        @Override
        public @Nullable List<String> convertToEntityAttribute(@Nullable String column) {
            return column == null ? null : List.of(column.split(","));
        }

    }

}
