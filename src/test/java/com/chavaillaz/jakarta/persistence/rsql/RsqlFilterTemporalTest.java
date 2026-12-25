package com.chavaillaz.jakarta.persistence.rsql;

import static jakarta.persistence.AccessType.PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.Access;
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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.hibernate.annotations.processing.Exclude;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.jakarta.persistence.repository.HibernateTest;

/**
 * Filters on dates and times, which the versions of Hibernate do not report alike.
 */
@DisplayName("RsqlFilter on dates and times")
class RsqlFilterTemporalTest extends HibernateTest {

    @BeforeAll
    static void setupAll() {
        setupSessionFactory(Shipment.class);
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

    private List<Long> ids(String rsql) {
        return inTransaction(entityManager -> {
            CriteriaBuilder criteriaBuilder = entityManager.getCriteriaBuilder();
            CriteriaQuery<Long> query = criteriaBuilder.createQuery(Long.class);
            Root<Shipment> root = query.from(Shipment.class);
            query.select(root.get("id"))
                    .where(RsqlFilter.of(RsqlDialect.DEFAULT.parse(rsql), Shipment.class, entityManager.getMetamodel()).toPredicate(criteriaBuilder, query, root))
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

}
