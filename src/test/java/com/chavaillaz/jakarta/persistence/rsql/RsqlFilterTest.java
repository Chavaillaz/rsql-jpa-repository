package com.chavaillaz.jakarta.persistence.rsql;

import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.ETHIOPIA;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.GEISHA;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.HARRAR;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.PANAMA;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.SIDAMO;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.YIRGACHEFFE;
import static com.chavaillaz.jakarta.persistence.repository.example.Coffees.namesOf;
import static jakarta.persistence.criteria.JoinType.LEFT;
import static org.apache.commons.lang3.StringUtils.substringBefore;
import static org.apache.commons.lang3.exception.ExceptionUtils.getThrowableList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaDelete;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.CriteriaUpdate;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Root;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

import cz.jirutka.rsql.parser.RSQLParserException;
import cz.jirutka.rsql.parser.ast.Arity;
import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;
import com.chavaillaz.jakarta.persistence.repository.example.CoffeeEntity;
import com.chavaillaz.jakarta.persistence.repository.example.Coffees;
import com.chavaillaz.jakarta.persistence.repository.example.RoasterEntity;
import com.chavaillaz.jakarta.persistence.repository.example.TastingNoteEntity;

/**
 * Filters with nothing but this package and the criteria API, as an application having no repository of the base
 * library around would: the filter is applied to a criteria query written by hand.
 */
@DisplayName("RsqlFilter")
class RsqlFilterTest extends HibernateTest {

    /**
     * A dialect holding two operators of an application, which compare the value and the pattern an argument is read as.
     */
    private static final RsqlDialect DIALECT = RsqlDialect.DEFAULT
            .withOperator(new ComparisonOperator("=holds=", Arity.nary(1)),
                    comparison -> comparison.criteriaBuilder().equal(comparison.path(), comparison.value()))
            .withOperator(new ComparisonOperator("=like=", Arity.nary(1)),
                    comparison -> comparison.criteriaBuilder().like(comparison.path(), comparison.pattern(comparison.arguments().get(0))));

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(CoffeeEntity.class, RoasterEntity.class, TastingNoteEntity.class);
    }

    @BeforeEach
    void brewTheMenu() {
        runInTransaction(Coffees::persistMenu);
    }

    private List<String> names(String rsql) {
        return names(rsql, UnaryOperator.identity());
    }

    /**
     * Selects the coffees matching the given query, ordered by name, through a criteria query of its own.
     */
    private List<String> names(String rsql, UnaryOperator<String> selectors) {
        return inTransaction(entityManager -> {
            RsqlFilter<CoffeeEntity> filter = RsqlFilter.of(
                    RsqlDialect.DEFAULT.parse(rsql),
                    CoffeeEntity.class,
                    entityManager.getMetamodel(),
                    RsqlDialect.DEFAULT,
                    selectors);
            assertThat(filter.entityType()).isEqualTo(CoffeeEntity.class);

            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<CoffeeEntity> query = criteriaBuilder.createQuery(CoffeeEntity.class);
            Root<CoffeeEntity> root = query.from(CoffeeEntity.class);
            query.where(filter.toPredicate(criteriaBuilder, query, root))
                    .orderBy(criteriaBuilder.asc(root.get("name")));

            return namesOf(entityManager.createQuery(query).getResultList());
        });
    }

    @Test
    @DisplayName("builds the predicate of a query on the root of a criteria query")
    void buildsThePredicateOnARoot() {
        assertThat(names("origin==" + ETHIOPIA + ";strength=gt=5")).containsExactly(HARRAR, SIDAMO);
        assertThat(names("name==g*")).containsExactly(GEISHA);
    }

    @Test
    @DisplayName("evaluates a comparison reaching through a collection in a subquery of its own")
    void evaluatesACollectionInASubquery() {
        assertThat(names("notes.flavour==Citrus;notes.flavour==Floral")).containsExactly(YIRGACHEFFE);
        assertThat(names("cupping.cuppedBy.name==\"Moka Brothers\"")).containsExactly(HARRAR, SIDAMO, YIRGACHEFFE);
    }

    /**
     * What fails a statement only shows on its database, whereas the refusal shows on any.
     */
    @ParameterizedTest
    @CsvSource({
            "org.hibernate.dialect.SQLServerDialect, 38, 1000, 1333",
            "org.hibernate.dialect.OracleDialect, 126, 130, 32767"})
    @DisplayName("refuses a number or a pattern the database in use does not hold, which would fail the statement")
    void refusesWhatTheDatabaseDoesNotHold(String dialect, int digits, int decimals, int brackets) {
        try (SessionFactory factory = sessionFactoryOf(dialect, CoffeeEntity.class, RoasterEntity.class, TastingNoteEntity.class)) {
            translate(factory, "price=gt=-" + "9".repeat(digits) + ".9");
            translate(factory, "price=in=(0e1000,1e-" + decimals + ")");
            translate(factory, "name=='" + "[".repeat(brackets) + "'");
            translate(factory, "description=holds=" + "x".repeat(40_000));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> translate(factory, "price=gt=-1e" + digits))
                    .withMessage("Cannot filter on property price with argument '-1e%d', which the property cannot hold", digits);
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> translate(factory, "price=in=(10,1e" + digits + ")"))
                    .withMessageEndingWith("which the property cannot hold");
            assertThatIllegalArgumentException()
                    .as("SQL Server is sent three characters for each bracket")
                    .isThrownBy(() -> translate(factory, "name!='" + "[".repeat(brackets + 1) + "'"));
            assertThatIllegalArgumentException()
                    .as("and an operator of its own builds no such pattern either, even for a large object")
                    .isThrownBy(() -> translate(factory, "description=like='" + "[".repeat(brackets + 1) + "'"));
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"price=gt=1e-131", "name=in=(Geisha,%s)", "name=lt=%s"})
    @DisplayName("refuses a number too close to zero for Oracle, and any text of more bytes than it compares")
    void refusesWhatOracleDoesNotHold(String rsql) {
        try (SessionFactory factory = sessionFactoryOf("org.hibernate.dialect.OracleDialect", CoffeeEntity.class, RoasterEntity.class, TastingNoteEntity.class)) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> translate(factory, rsql.formatted("é".repeat(16_384))))
                    .withMessageEndingWith("which the property cannot hold");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.hibernate.dialect.H2Dialect", "org.hibernate.dialect.MySQLDialect", "org.hibernate.dialect.PostgreSQLDialect"})
    @DisplayName("takes any number and any text on a database holding them")
    void takesWhatTheDatabaseHolds(String dialect) {
        try (SessionFactory factory = sessionFactoryOf(dialect, CoffeeEntity.class, RoasterEntity.class, TastingNoteEntity.class)) {
            assertThatNoException().isThrownBy(() -> translate(factory, "price=in=(1e1000,1e-1000);name==" + "x".repeat(40_000)));
        }
    }

    /**
     * Translates a filter on the coffees without running it.
     */
    private static void translate(SessionFactory factory, String rsql) {
        CriteriaBuilder criteriaBuilder = factory.getCriteriaBuilder();
        CriteriaQuery<CoffeeEntity> query = criteriaBuilder.createQuery(CoffeeEntity.class);
        RsqlFilter.of(DIALECT.parse(rsql), CoffeeEntity.class, factory.getMetamodel(), DIALECT, UnaryOperator.identity())
                .toPredicate(criteriaBuilder, query, query.from(CoffeeEntity.class));
    }

    private static <E> RsqlFilter<E> filter(EntityManager entityManager, Class<E> entityType, String rsql) {
        return RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), entityType, entityManager.getMetamodel());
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

    @Test
    @DisplayName("restricts a bulk update and a bulk deletion, neither of which joins anything")
    void restrictsABulkStatement() {
        String rsql = "coffee.roaster.name==\"Moka Brothers\";coffee.roaster.coffees.notes.flavour==Nutty";
        recordStatements();

        int updated = inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaUpdate<TastingNoteEntity> update = criteriaBuilder.createCriteriaUpdate(TastingNoteEntity.class);
            Root<TastingNoteEntity> root = update.from(TastingNoteEntity.class);
            update.set("flavour", "Smoky").where(filter(entityManager, TastingNoteEntity.class, rsql).toPredicate(criteriaBuilder, update, root));
            return entityManager.createQuery(update).executeUpdate();
        });

        int deleted = delete(TastingNoteEntity.class, "coffee.roaster.coffees.notes.flavour==Smoky");

        assertThat(updated).as("the notes of the coffees of Moka Brothers, one of which is nutty").isEqualTo(5);
        assertThat(deleted).as("the notes of a roaster having a smoky one, which are the same").isEqualTo(5);
        assertThat(statements())
                .hasSize(2)
                .allSatisfy(sql -> assertThat(substringBefore(sql, "exists")).doesNotContain(" join "));
    }

    @Test
    @DisplayName("refuses a deletion by an element of a collection it empties first, which would then find nothing to delete")
    void refusesADeletionByAnElement() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> delete(CoffeeEntity.class, "certifications==Organic"))
                .withMessage("Cannot filter a deletion on property certifications: Hibernate would empty its collection before looking for the entities to delete");
        assertThatIllegalArgumentException()
                .as("wherever the query looks for it")
                .isThrownBy(() -> delete(CoffeeEntity.class, "origin==" + PANAMA + ",(strength=gt=5;blend.origin==null)"))
                .withMessageStartingWith("Cannot filter a deletion on property blend.origin");

        assertThat(names("certifications==Organic")).as("what a refused deletion leaves").containsExactly(SIDAMO);
    }

    @Test
    @DisplayName("deletes the entities having no element, and by an element of what other entities hold")
    void deletesByAnotherCollection() {
        assertThat(delete(TastingNoteEntity.class, "coffee.certifications==Fairtrade")).as("a note of each such coffee").isEqualTo(2);
        assertThat(names("certifications==Fairtrade")).containsExactly(HARRAR, SIDAMO);

        assertThat(delete(TastingNoteEntity.class, "coffee.certifications==null")).as("every other note").isEqualTo(7);
        assertThat(delete(CoffeeEntity.class, "certifications==null")).as("the coffees nothing certifies").isEqualTo(5);
        assertThat(delete(CoffeeEntity.class, "certifications=in=(Organic,null)")).isEqualTo(1);
        assertThat(names("strength=gt=0")).containsExactly(HARRAR);
    }

    /**
     * Selects the coffees matching the given query, ordered by name, on a root the application joins as well.
     */
    private List<String> joinedNames(String rsql, BiConsumer<CriteriaBuilder, Root<CoffeeEntity>> joins) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<CoffeeEntity> query = criteriaBuilder.createQuery(CoffeeEntity.class);
            Root<CoffeeEntity> root = query.from(CoffeeEntity.class);
            joins.accept(criteriaBuilder, root);
            query.where(filter(entityManager, CoffeeEntity.class, rsql).toJoinedPredicate(criteriaBuilder, query, root))
                    .orderBy(criteriaBuilder.asc(root.get("name")));

            recordStatements();
            return namesOf(entityManager.createQuery(query).getResultList());
        });
    }

    @Test
    @DisplayName("joins an association once on a root allowing it, whatever reaches through it")
    void joinsAnAssociationOnTheRoot() {
        assertThat(joinedNames("roaster.name==Kaldi*,roaster.country==Nowhere", (criteriaBuilder, root) -> { }))
                .containsExactly(HARRAR, SIDAMO, YIRGACHEFFE);

        assertThat(statements()).singleElement(STRING)
                .doesNotContain("exists")
                .containsOnlyOnce(" roaster ");
    }

    @Test
    @DisplayName("reuses no join of the application, which may leave out the associations a comparison is about")
    void reusesNoJoinOfTheApplication() {
        assertThat(joinedNames("roaster.name==Kaldi*", (criteriaBuilder, root) -> {
            Join<CoffeeEntity, RoasterEntity> roaster = root.join("roaster", LEFT);
            roaster.on(criteriaBuilder.equal(roaster.get("name"), "Moka Brothers"));
        })).containsExactly(HARRAR, SIDAMO, YIRGACHEFFE);

        assertThat(joinedNames("roaster.name==Kaldi*", (criteriaBuilder, root) -> root.join("roaster")))
                .containsExactly(HARRAR, SIDAMO, YIRGACHEFFE);
        assertThat(statements()).singleElement(STRING).containsSubsequence(" roaster ", " roaster ");
    }

    @Test
    @DisplayName("resolves the selectors of the consumers into the attribute paths of the entity")
    void resolvesTheSelectors() {
        Map<String, String> properties = Map.of("country", "origin");
        UnaryOperator<String> selectors = selector -> {
            String property = properties.get(selector);
            if (property == null) {
                throw new IllegalArgumentException("Cannot filter on unknown property " + selector);
            }
            return property;
        };

        assertThat(names("country==" + ETHIOPIA, selectors)).containsExactly(HARRAR, SIDAMO, YIRGACHEFFE);
        assertThatIllegalArgumentException()
                .as("a selector no property exposes is refused by the resolution itself")
                .isThrownBy(() -> names("origin==" + ETHIOPIA, selectors))
                .withMessage("Cannot filter on unknown property origin");
        assertThatIllegalArgumentException()
                .as("a resolution returning nothing rather than raising, as a map lookup does")
                .isThrownBy(() -> names("origin==" + ETHIOPIA, properties::get))
                .withMessage("Cannot filter on unknown property origin");
    }

    @Test
    @DisplayName("quotes an unknown selector abbreviated, a whole one flooding the logs of the application")
    void abbreviatesAnUnknownSelector() {
        String selector = "caffeine".repeat(25_000);

        assertThatIllegalArgumentException()
                .as("a selector is consumer sent and unbounded wherever the selectors are taken as they are sent")
                .isThrownBy(() -> names(selector + "==high"))
                .satisfies(refusal -> assertThat(refusal.getMessage())
                        .startsWith("Cannot filter on unknown property caffeine")
                        .endsWith("...")
                        .hasSizeLessThan(200));
        assertThatIllegalArgumentException()
                .as("whatever a resolution naming the whole selector, such as that of a repository, says of it")
                .isThrownBy(() -> names(selector + "==high", unknown -> {
                    throw new IllegalArgumentException("Cannot sort or filter on unknown property " + unknown);
                }))
                .satisfies(refusal -> assertThat(refusal.getMessage().length()).isLessThan(200));
    }

    /**
     * A query parameter takes hundreds of kilobytes, here where the tilde stands, which the refusal would otherwise repeat,
     * and each of its causes once more.
     */
    @ParameterizedTest(name = "{0} with a long run of {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "strength~==strong | .",
            "strength=~=5      | x",
            "name=='~          | x",
            "strength==~       | x",
            "lot=gt=~          | x"})
    @DisplayName("refuses a query without repeating the long part of it, neither itself nor in a cause")
    void repeatsNoLongPart(String rsql, String part) {
        String query = rsql.replace("~", part.repeat(200_000));

        assertThatThrownBy(() -> names(query))
                .isInstanceOfAny(IllegalArgumentException.class, RSQLParserException.class)
                .satisfies(refusal -> assertThat(getThrowableList(refusal))
                        .extracting(raised -> raised.getMessage().length())
                        .allMatch(length -> length < 700));
    }

    @Test
    @DisplayName("refuses a malformed query, an unknown property and a query nested too deeply")
    void refusesAMalformedQuery() {
        assertThatThrownBy(() -> names("origin=!=")).isInstanceOf(RSQLParserException.class);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> names("caffeine==high"))
                .withMessage("Cannot filter on unknown property caffeine");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> names("(".repeat(10_000) + "origin==" + ETHIOPIA + ")".repeat(10_000)))
                .withMessage("Cannot filter with an RSQL query nesting its parentheses deeper than %d levels", RsqlDialect.MAX_NESTING_DEPTH);
    }

    @Test
    @DisplayName("refuses a query too long to be parsed in reasonable time, before parsing it")
    void refusesATooLongQuery() {
        String query = "name==" + "x".repeat(499_994);

        assertThatNoException().isThrownBy(() -> RsqlDialect.DEFAULT.parse(query));
        assertThatIllegalArgumentException()
                .as("the parser takes seconds to read an argument of a few megabytes")
                .isThrownBy(() -> RsqlDialect.DEFAULT.parse(query + "x"))
                .withMessage("Cannot filter with an RSQL query of more than 500000 characters");
    }

}
