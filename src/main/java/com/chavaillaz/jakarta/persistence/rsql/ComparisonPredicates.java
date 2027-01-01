package com.chavaillaz.jakarta.persistence.rsql;

import static com.chavaillaz.jakarta.persistence.rsql.RsqlComparison.WILDCARDS;
import static jakarta.persistence.criteria.CriteriaBuilder.Trimspec.TRAILING;
import static org.apache.commons.lang3.StringUtils.containsAny;
import static org.apache.commons.lang3.StringUtils.containsOnly;
import static org.apache.commons.lang3.StringUtils.isAsciiPrintable;
import static org.apache.commons.lang3.StringUtils.stripEnd;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

import org.hibernate.query.criteria.HibernateCriteriaBuilder;
import org.jspecify.annotations.Nullable;

/**
 * Predicates of the RSQL comparison operators, as {@link RsqlDialect#DEFAULT} holds them.
 * <p>
 * A string compared with {@code ==} or {@code !=} is matched against its argument as a pattern, where {@code *}
 * stands for any characters, ignoring the case, which is the RSQL convention, unless an attribute converter stores it
 * as another text; anything else is compared to the very value its argument spells, the {@code null} literal comparing a
 * property to nothing. A large object only compares to that literal, and has no order.
 * <p>
 * A pattern is lowered in the root locale rather than in the default one, so that the same filter means the same
 * wherever the application runs. One holding a letter some database lowers its own way, such as the I of Istanbul,
 * dotless in a Turkish locale, or the sigma ending a Greek word, is lowered by the database, as what it is matched
 * against, so that a value matches itself. Any other is not, since a database may lower it anew for each row it reads.
 */
final class ComparisonPredicates {

    private ComparisonPredicates() {
        // This utility class should not be instantiated
    }

    /**
     * Matches the entities whose property equals the argument, a string being matched against it as a pattern and
     * the {@code null} literal matching those having none.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate equal(RsqlComparison comparison) {
        CriteriaBuilder criteriaBuilder = comparison.criteriaBuilder();
        Object value = comparison.value();
        if (value == null) {
            return criteriaBuilder.isNull(comparison.path());
        }
        comparison.requireNoLargeObject();
        if (value instanceof String text) {
            return matches(comparison, text);
        }
        return criteriaBuilder.equal(comparison.path(), comparison.held(value));
    }

    /**
     * Matches the entities whose property differs from the argument, a string being matched against it as a
     * pattern and the {@code null} literal matching those having one.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate notEqual(RsqlComparison comparison) {
        CriteriaBuilder criteriaBuilder = comparison.criteriaBuilder();
        Object value = comparison.value();
        if (value == null) {
            return criteriaBuilder.isNotNull(comparison.path());
        }
        comparison.requireNoLargeObject();
        if (value instanceof String text) {
            return criteriaBuilder.not(matches(comparison, text));
        }
        return criteriaBuilder.notEqual(comparison.path(), comparison.held(value));
    }

    /**
     * Matches the entities whose property matches a text as a pattern, ignoring the case. One an attribute converter
     * stores as another text equals it instead, its column holding nothing a pattern could match.
     *
     * @param comparison The comparison to build the predicate of
     * @param text       The text to match, with its wildcards
     * @return The corresponding predicate
     * @throws IllegalArgumentException if the text is a pattern the converter of the property stores as another one
     */
    private static Predicate matches(RsqlComparison comparison, String text) {
        CriteriaBuilder criteriaBuilder = comparison.criteriaBuilder();
        String stored = comparison.stored(text);
        boolean wildcards = containsAny(text, WILDCARDS);
        if (!wildcards && !stored.equalsIgnoreCase(text)) {
            return criteriaBuilder.equal(comparison.path(), comparison.held(text));
        }
        if (wildcards && !containsOnly(text, WILDCARDS) && !stored.strip().equalsIgnoreCase(text.strip())) {
            // Only a text stored as it is, but for its case or the whitespace around it, can match a pattern
            throw comparison.unsupported();
        }

        boolean padded = comparison.isPadded();
        Expression<String> lowered = criteriaBuilder.lower(padded ? unpadded(criteriaBuilder, comparison.path()) : comparison.path());
        String pattern = comparison.pattern(padded ? "." + stripEnd(text, " ") : text);
        Predicate like = criteriaBuilder.like(lowered, pattern.toLowerCase(Locale.ROOT));
        if (pattern.codePoints().allMatch(ComparisonPredicates::isLoweredAlike)) {
            return like;
        }

        Expression<String> value = ((HibernateCriteriaBuilder) criteriaBuilder).value(pattern);
        Predicate loweredByDatabase = criteriaBuilder.like(lowered, criteriaBuilder.lower(value));
        // Most databases lower a sigma ending a word as any other, and some of them nothing but the letters of ASCII
        return isAsciiPrintable(pattern) ? loweredByDatabase : criteriaBuilder.or(like, loweredByDatabase);
    }

    /**
     * Gets the text of a column of fixed length without the spaces padding it, after a dot the pattern starts with as well:
     * Oracle reads a text made of nothing else as {@code null}, which no comparison would match any longer.
     *
     * @param criteriaBuilder The builder to use
     * @param path            The path of the property the column holds
     * @return The corresponding expression, {@code null} for a property having no value
     */
    private static Expression<String> unpadded(CriteriaBuilder criteriaBuilder, Expression<String> path) {
        return criteriaBuilder.selectCase(String.class)
                .when(criteriaBuilder.isNotNull(path), criteriaBuilder.trim(TRAILING, criteriaBuilder.concat(criteriaBuilder.literal("."), path)));
    }

    /**
     * Tells whether Java and every database lower a letter alike, as they do those of ASCII, except for the I, dotless in a
     * Turkish locale.
     *
     * @param letter The letter to check
     * @return {@code true} if there is nothing to lower or a single way to do so, {@code false} otherwise
     */
    private static boolean isLoweredAlike(int letter) {
        return letter == Character.toLowerCase(letter) || (letter < 128 && letter != 'I');
    }

    /**
     * Matches the entities whose property is strictly greater than the argument.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate greaterThan(RsqlComparison comparison) {
        return order(comparison, CriteriaBuilder::greaterThan, sign -> sign > 0);
    }

    /**
     * Matches the entities whose property is greater than or equal to the argument.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate greaterThanOrEqual(RsqlComparison comparison) {
        return order(comparison, CriteriaBuilder::greaterThanOrEqualTo, sign -> sign >= 0);
    }

    /**
     * Matches the entities whose property is strictly less than the argument.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate lessThan(RsqlComparison comparison) {
        return order(comparison, CriteriaBuilder::lessThan, sign -> sign < 0);
    }

    /**
     * Matches the entities whose property is less than or equal to the argument.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate lessThanOrEqual(RsqlComparison comparison) {
        return order(comparison, CriteriaBuilder::lessThanOrEqualTo, sign -> sign <= 0);
    }

    /**
     * Matches the entities whose property is one of the arguments, none matching nothing and the {@code null} literal
     * matching those having no such value.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate in(RsqlComparison comparison) {
        Path<Object> path = comparison.path();
        List<@Nullable Object> values = comparison.values().stream().map(comparison::held).toList();
        List<@Nullable Object> present = values.stream().filter(Objects::nonNull).toList();
        if (!present.isEmpty()) {
            comparison.requireNoLargeObject();
        }
        if (present.size() == values.size()) {
            return path.in(values);
        }

        // No database equals anything to a null, nor tells what differs from one
        Predicate isNull = isNull(comparison);
        return present.isEmpty() ? isNull : comparison.criteriaBuilder().or(path.in(present), isNull);
    }

    /**
     * Matches the entities whose property is none of the arguments, none matching everything and the {@code null}
     * literal leaving out those having no such value.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate notIn(RsqlComparison comparison) {
        return comparison.criteriaBuilder().not(in(comparison));
    }

    /**
     * Matches the entities having no such property value, as {@code ==null} does, a collection having none when it is
     * empty.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate isNull(RsqlComparison comparison) {
        return comparison.criteriaBuilder().isNull(comparison.path());
    }

    /**
     * Matches the entities having such a property value, as {@code !=null} does.
     *
     * @param comparison The comparison to build the predicate of
     * @return The corresponding predicate
     */
    static Predicate isNotNull(RsqlComparison comparison) {
        return comparison.criteriaBuilder().isNotNull(comparison.path());
    }

    /**
     * Orders the property of a comparison against its argument, the path being refused for a property nothing
     * orders and the argument being read as the very type of that property. An enumeration follows the order of its
     * constants, where its column may hold their names or what an attribute converter makes of them.
     *
     * @param comparison The comparison to build the predicate of
     * @param ordering   The ordering comparison to build
     * @param matching   Whether a constant matches, given the sign of its comparison to the argument
     * @return The corresponding predicate
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Predicate order(RsqlComparison comparison, Ordering ordering, IntPredicate matching) {
        Path<Comparable<Object>> path = comparison.orderedPath();
        // Even against a null, since not every database orders a large object
        comparison.requireNoLargeObject();
        Object value = comparison.value();
        if (value instanceof Enum<?> constant) {
            return path.in(Stream.of(constant.getDeclaringClass().getEnumConstants())
                    .filter(other -> matching.test(other.ordinal() - constant.ordinal()))
                    .map(comparison::held)
                    .toList());
        }
        // Both sides hold the very type of the compared property, which the ordered path checked to be comparable
        return ordering.compare(comparison.criteriaBuilder(), path, (Comparable) value);
    }

    /**
     * An ordering comparison of the criteria builder, such as {@link CriteriaBuilder#greaterThan}.
     */
    @FunctionalInterface
    private interface Ordering {

        /**
         * Builds the predicate ordering an expression against a value.
         *
         * @param criteriaBuilder The builder to use
         * @param path            The path of the compared property
         * @param value           The value to compare it to, {@code null} matching nothing
         * @return The corresponding predicate
         */
        Predicate compare(CriteriaBuilder criteriaBuilder, Expression<Comparable<Object>> path, @Nullable Comparable<Object> value);

    }

}
