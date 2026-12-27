package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.AccessType.PROPERTY;
import static java.time.ZoneOffset.UTC;
import static java.time.temporal.ChronoField.NANO_OF_SECOND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hibernate.annotations.TimeZoneStorageType.COLUMN;

import jakarta.persistence.Access;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Converter;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Table;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import jakarta.persistence.metamodel.SingularAttribute;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import cz.jirutka.rsql.parser.ast.ComparisonOperator;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.TimeZoneStorage;
import org.hibernate.annotations.processing.Exclude;
import org.hibernate.cfg.Configuration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;

/**
 * Filters on dates and times, which the versions of Hibernate do not report alike, nor the databases hold.
 */
@DisplayName("RsqlFilter on dates and times")
class RsqlFilterTemporalTest extends HibernateTest {

    /**
     * An operator of an application, as one comparing a property to a period.
     */
    private static final ComparisonOperator AT = new ComparisonOperator("=at=");

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(Shipment.class, Departure.class);
    }

    private static Shipment shipment(long id, Date date) {
        Shipment shipment = new Shipment();
        shipment.id = id;
        shipment.sentAt = date;
        shipment.packedAt = date;
        shipment.voyage.setArrivedAt(date);
        shipment.stops.add(date);
        shipment.signatures.put("Customs", date);
        return shipment;
    }

    private static Departure departure(long id, LocalDateTime date) {
        Departure departure = new Departure();
        departure.id = id;
        departure.gateClosesAt = date.toLocalTime();
        departure.boardedAt = date;
        departure.leftAt = date.toInstant(UTC);
        departure.arrivedAt = date.atOffset(UTC);
        departure.clearedAt = date.atOffset(UTC);
        departure.landedAt = date.atZone(UTC);
        departure.loggedAt = Timestamp.valueOf(date);
        departure.calls.add(date.toInstant(UTC));
        return departure;
    }

    private List<Long> ids(String rsql) {
        return ids(Shipment.class, rsql);
    }

    private <E> List<Long> ids(Class<E> entityType, String rsql) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<E> root = query.from(entityType);
            query.select(root.get("id"))
                    .where(RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), entityType, entityManager.getMetamodel()).toPredicate(criteriaBuilder, query, root))
                    .orderBy(criteriaBuilder.asc(root.get("id")));
            return entityManager.createQuery(query).getResultList();
        });
    }

    /**
     * Hibernate before 7.3 reports such a date as the type of {@code java.sql} it binds it as, written otherwise.
     */
    @ParameterizedTest
    @ValueSource(strings = {"packedAt", "sentAt", "voyage.arrivedAt", "stops", "signatures"})
    @DisplayName("reads a java.util.Date in the documented formats, wherever the entity declares it")
    void readsADateWhereverItIsDeclared(String property) {
        persist(shipment(1, Timestamp.valueOf("2024-01-01 10:00:00")), shipment(2, Timestamp.valueOf("2024-06-01 00:00:00")));

        assertThat(ids(property + "=ge=2024-06-01")).containsExactly(2L);
        assertThat(ids(property + "==2024-01-01T10:00:00")).containsExactly(1L);
    }

    @Test
    @DisplayName("reads a java.util.Date as one even where Hibernate reports what it binds it as, as it did before 7.3")
    void readsADateReportedAsATimestamp() {
        EntityType<Shipment> shipment = sessionFactory.getMetamodel().entity(Shipment.class);
        SingularAttribute<?, ?> packedAt = answering(SingularAttribute.class, shipment.getSingularAttribute("packedAt"), "getJavaType", Timestamp.class);
        Metamodel metamodel = answering(Metamodel.class, sessionFactory.getMetamodel(), "managedType",
                answering(EntityType.class, shipment, "getAttribute", packedAt));

        assertThat(PropertyPath.resolve(metamodel, Shipment.class, "packedAt", "packedAt").javaType()).isEqualTo(Date.class);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
            "boardedAt, 2024-01-01T23:59:59.999999999",
            "leftAt, 2024-01-01T23:59:59.999999999Z",
            "arrivedAt, 2024-01-01T23:59:59.999999999Z",
            "landedAt, 2024-01-01T23:59:59.999999999Z",
            "loggedAt, '2024-01-01 23:59:59.999999999'",
            "calls, 2024-01-01T23:59:59.999999999Z"})
    @DisplayName("ends a day at its last nanosecond, rather than at the midnight after it")
    void endsADayAtItsLastNanosecond(String property, String last) {
        LocalDateTime noon = LocalDateTime.of(2024, 1, 1, 12, 0);
        persist(departure(1, noon), departure(2, noon.plusHours(12)));

        assertThat(ids(Departure.class, property + "=le=" + last)).containsExactly(1L);
        assertThat(ids(Departure.class, property + "=gt=" + last)).containsExactly(2L);
        assertThat(ids(Departure.class, property + "=in=(" + last + ")")).isEmpty();
    }

    /**
     * Hibernate describes such a date and time as an embeddable of both columns, which nothing orders otherwise.
     */
    @Test
    @DisplayName("orders a date and time whose offset is held in a column of its own")
    void ordersADateAndTimeWithAnOffsetColumn() {
        LocalDateTime noon = LocalDateTime.of(2024, 1, 1, 12, 0);
        persist(departure(1, noon), departure(2, noon.plusHours(12)));

        assertThat(ids(Departure.class, "clearedAt=gt=2024-01-01T12:00:00Z")).containsExactly(2L);
        assertThat(ids(Departure.class, "clearedAt=le=2024-01-01T12:00:00Z")).containsExactly(1L);
        assertThat(ids(Departure.class, "clearedAt=ge=null")).isEmpty();
    }

    @Test
    @DisplayName("ends a day at the last nanosecond of a time of day, rather than at the midnight before it")
    void endsADayAtTheLastNanosecondOfATime() {
        LocalDateTime noon = LocalDateTime.of(2024, 1, 1, 12, 0);
        persist(departure(1, noon), departure(2, noon.plusHours(12)));

        assertThat(ids(Departure.class, "gateClosesAt=le=23:59:59.999999999")).containsExactly(1L, 2L);
        assertThat(ids(Departure.class, "gateClosesAt=lt=23:59:59.999999999")).containsExactly(1L, 2L);
        assertThat(ids(Departure.class, "gateClosesAt=ge=23:59:59.999999999")).isEmpty();
        assertThat(ids(Departure.class, "gateClosesAt==23:59:59.999999999")).isEmpty();
    }

    /**
     * What a driver rounds only shows on its database, whereas the value an operator is given shows on any.
     */
    @ParameterizedTest
    @CsvSource({
            "org.hibernate.dialect.PostgreSQLDialect, 999999000",
            "org.hibernate.dialect.CockroachDialect, 999999000",
            "org.hibernate.dialect.MySQLDialect, 999999000",
            "org.hibernate.dialect.SQLServerDialect, 999999900",
            "org.hibernate.dialect.OracleDialect, 999999999",
            "org.hibernate.dialect.H2Dialect, 999999999"})
    @DisplayName("cuts the digits of a time the driver of the database would round, and no other, for an operator of its own as well")
    void cutsATime(String dialect, int nanoseconds) {
        try (SessionFactory factory = new Configuration()
                .addAnnotatedClass(Departure.class)
                .setProperty("hibernate.dialect", dialect)
                .setProperty("hibernate.boot.allow_jdbc_metadata_access", "false")
                .setProperty("hibernate.hbm2ddl.auto", "none")
                .buildSessionFactory()) {
            assertThat(nanoseconds(factory, "boardedAt=at=2024-01-01T23:59:59.999999999")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "leftAt=at=2024-01-01T23:59:59.999999999Z")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "arrivedAt=at=2024-01-01T23:59:59.999999999+02:00")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "landedAt=at=2024-01-01T23:59:59.999999999Z")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "loggedAt=at='2024-01-01 23:59:59.999999999'")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "calls=at=2024-01-01T23:59:59.999999999Z")).isEqualTo(nanoseconds);
            assertThat(nanoseconds(factory, "gateClosesAt=at=23:59:59.999999999")).as("a java.sql.Time holds milliseconds").isEqualTo(999_000_000);
            assertThat(nanoseconds(factory, "measuredAt=at=2024-01-01T23:59:59.999999999Z")).as("a number holds every digit").isEqualTo(999_999_999);
        }
    }

    /**
     * Gets the nanoseconds of the value an operator is given for the only comparison of a filter.
     */
    private static int nanoseconds(SessionFactory factory, String rsql) {
        List<Object> values = new ArrayList<>();
        RsqlDialect dialect = RsqlDialect.DEFAULT.withOperator(AT, comparison -> {
            values.add(comparison.value());
            return comparison.criteriaBuilder().conjunction();
        });
        CriteriaQuery<Departure> query = factory.getCriteriaBuilder().createQuery(Departure.class);
        RsqlFilter.of(dialect.parse(rsql), Departure.class, factory.getMetamodel(), dialect, UnaryOperator.identity())
                .toPredicate(factory.getCriteriaBuilder(), query, query.from(Departure.class));
        return values.get(0) instanceof Timestamp timestamp ? timestamp.getNanos() : ((Temporal) values.get(0)).get(NANO_OF_SECOND);
    }

    /**
     * Answers like the given object, but for a single method.
     */
    private static <T> T answering(Class<T> type, T object, String method, Object answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, called, arguments) -> called.getName().equals(method) ? answer : called.invoke(object, arguments)));
    }

    /**
     * What is sent, at a time of the type its subclass sets. A static metamodel of it and of what extends it would hold
     * raw types, which the compiler warns about.
     */
    @Exclude
    @MappedSuperclass
    static class Sent<T> {

        @Id
        protected Long id;

        protected @Nullable T sentAt;

    }

    @Exclude
    @Entity(name = "Shipment")
    @Table(name = "shipment")
    static class Shipment extends Sent<Date> {

        private @Nullable Date packedAt;

        @Embedded
        private Voyage<Date> voyage = new Voyage<>();

        @ElementCollection
        private List<Date> stops = new ArrayList<>();

        @ElementCollection
        private Map<String, Date> signatures = new HashMap<>();

    }

    @Exclude
    @Embeddable
    @Access(PROPERTY)
    static class Voyage<T> {

        private @Nullable T arrivedAt;

        public @Nullable T getArrivedAt() {
            return arrivedAt;
        }

        public void setArrivedAt(@Nullable T arrivedAt) {
            this.arrivedAt = arrivedAt;
        }

    }

    /**
     * A departure, with every type of date and time.
     */
    @Entity(name = "Departure")
    @Table(name = "departure")
    static class Departure {

        @Id
        private Long id;

        private @Nullable LocalTime gateClosesAt;

        private @Nullable LocalDateTime boardedAt;

        private @Nullable Instant leftAt;

        private @Nullable OffsetDateTime arrivedAt;

        @TimeZoneStorage(COLUMN)
        private @Nullable OffsetDateTime clearedAt;

        private @Nullable ZonedDateTime landedAt;

        private @Nullable Timestamp loggedAt;

        @ElementCollection
        private List<Instant> calls = new ArrayList<>();

        @Column(precision = 19, scale = 9)
        @Convert(converter = SecondsConverter.class)
        private @Nullable Instant measuredAt;

    }

    /**
     * Stores an instant as a number of seconds, with every digit it holds.
     */
    @Converter
    static class SecondsConverter implements AttributeConverter<Instant, BigDecimal> {

        @Override
        public @Nullable BigDecimal convertToDatabaseColumn(@Nullable Instant instant) {
            return instant == null ? null : BigDecimal.valueOf(instant.getEpochSecond()).add(BigDecimal.valueOf(instant.getNano(), 9));
        }

        @Override
        public @Nullable Instant convertToEntityAttribute(@Nullable BigDecimal seconds) {
            return seconds == null ? null : Instant.ofEpochSecond(seconds.longValue(), seconds.remainder(BigDecimal.ONE).movePointRight(9).longValue());
        }

    }

}
