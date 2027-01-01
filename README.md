# RSQL JPA Repository

![Quality Gate](https://github.com/chavaillaz/rsql-jpa-repository/actions/workflows/code-quality.yml/badge.svg)
![Dependency Check](https://github.com/chavaillaz/rsql-jpa-repository/actions/workflows/dependency-check.yml/badge.svg)
[![Maven Central](https://maven-badges.sml.io/sonatype-central/com.chavaillaz/rsql-jpa-repository/badge.svg?subject=Maven%20Central&color=blue)](https://maven-badges.sml.io/sonatype-central/com.chavaillaz/rsql-jpa-repository)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

Dynamic [RSQL](https://github.com/jirutka/rsql-parser) filtering extension for
[light-jpa-repository](https://github.com/chavaillaz/light-jpa-repository).

It lets the API consumers of a repository combine filter conditions dynamically as a query string, such as
`origin==Ethiopia;strength=gt=5`, on top of the pagination, sorting and type-safe filtering already provided by the
base library. It is a separate artifact so that a consumer only needing the base library's typed queries does not
have to pull in the RSQL parser and the translation of its expressions into criteria.

## Requirements

- **Java 21** or later
- **Jakarta Persistence 3.2**
- **Hibernate ORM 7.4.15** or a later 7.x as the provider, such as the one Quarkus 3.40.2 or Spring Boot 4.1.3 brings

Hibernate is the only one to bring, except on the [module path](#installation): it is a provided dependency, as it is
for the base library, and it is not interchangeable, the translation reading the Hibernate query tree to refuse an
argument the attribute converter of a property cannot hold. The base library and the
[rsql-parser](https://github.com/nstdio/rsql-parser) the expressions are parsed with come with the artifact.

## Installation

The dependency is available in maven central (see badge for version):

```xml
<dependency>
    <groupId>com.chavaillaz</groupId>
    <artifactId>rsql-jpa-repository</artifactId>
</dependency>
```

See the base library's [installation instructions](https://github.com/chavaillaz/light-jpa-repository#installation)
for the Hibernate and static metamodel setup both artifacts rely on.

An application on the module path requires `com.chavaillaz.jakarta.persistence.rsql` and, outside a container, also has
to bring `jakarta.cdi:jakarta.cdi-api`: it does not start without this API and the Jakarta Interceptors coming with it,
which the module of Jakarta Transactions requires.

### Snapshots

Every push to `master` passing the code quality checks publishes its snapshot, under the version of its POM, to
[GitHub Packages](https://github.com/chavaillaz/rsql-jpa-repository/packages), for an application to try a change
before its release. Maven downloads the latest build of that version once it looks for a newer one: once a day,
or at every build run with `-U`. GitHub asks for a token to download from it, even for a public package: a
personal access token (classic) with the `read:packages` scope, which goes in the settings of Maven
(`~/.m2/settings.xml`) under the identifier of the repository the application declares:

```xml
<repository>
    <id>github-rsql-jpa-repository</id>
    <url>https://maven.pkg.github.com/chavaillaz/rsql-jpa-repository</url>
    <releases>
        <enabled>false</enabled>
    </releases>
</repository>
```

```xml
<server>
    <id>github-rsql-jpa-repository</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>YOUR_TOKEN</password>
</server>
```

## Usage

Extend `RsqlRepository` instead of the base `Repository`, and `AbstractRsqlRepository` instead of
`AbstractRepository`. Everything the base library documents — the searchable properties, the default ordering, the
`Restriction`/`Criteria` based typed queries, offset and cursor pagination — stays available unchanged, since
`AbstractRsqlRepository` extends `AbstractRepository`:

```java
public interface CoffeeRepository extends RsqlRepository<CoffeeEntity, Long> {

    List<CoffeeEntity> findByOrigin(String origin);

}
```

```java
@Transactional
@JpaRepository
@ApplicationScoped
public class CoffeeRepositoryJpa extends AbstractRsqlRepository<CoffeeEntity, Long> implements CoffeeRepository {

    @Inject
    public CoffeeRepositoryJpa(EntityManager entityManager) {
        super(entityManager, CoffeeEntity.class);
    }

    @Override
    public List<CoffeeEntity> findByOrigin(String origin) {
        return search(Restriction.equal(CoffeeEntity_.origin, origin));
    }

}
```

`RsqlRepository` adds `search(String rsql, ...)` and `count(String rsql)` to the contract, with the same no, offset
and cursor pagination overloads as the base library's `findAll`:

```java
coffeeRepository.search("origin==Ethiopia;strength=gt=5", Pageable.of(0, 20, Sort.parse("-price")));
coffeeRepository.search("notes.flavour==Citrus,notes.flavour==Floral", Cursor.first(20, Sort.NONE));
coffeeRepository.count("origin==Ethiopia");
```

A blank or `null` query falls back to `findAll`/`count()`.

## Filtering rules

### Selectors

RSQL filtering and sorting share the very same `searchableProperties()` override of the repository: an RSQL
selector must either be one of the declared public names, or already be the entity attribute path one of them is
aliased to — so `roaster==...` works, and so does `roaster.name==...` since `roaster` already exposes it, but a path
that is the target of no declared property is rejected. A selector spelled like a declared name always designates that
property, even if another one is aliased to an attribute of the same name. When `searchableProperties()` is not
overridden, every attribute of the entity is reachable as is, nested and collection properties included, such as
`notes.flavour`.

A selector is then resolved against the metamodel, attribute by attribute, and each of them is navigated as its
kind requires: an association is joined, a collection has its elements compared one by one, and an embeddable is
read on the spot, or joined when an association behind it has to be. A selector therefore reaches up to 10 attributes
deep into the model, such as `notes.coffee.roaster.name` through a collection and two associations, or
`cupping.cuppedBy.name` through an embeddable, and every attribute of the elements of a collection is named on the
elements themselves, such as the `blend.share` of a blend component. A selector naming an attribute the entity does
not have, or reaching through an attribute that has none, such as `name.origin`, is rejected.

An association or an embeddable named as the last attribute of a selector is compared as a whole, which only the
`null` argument and the null operators do: `roaster==null` matches the entities having no roaster, one softly deleted
or hidden by an `@SQLRestriction` counting as none, and `roaster=notnull=` those having one. A collection of entities
or embeddables, on the other hand, is rejected as one, `roaster.coffees==null` comparing nothing an argument can be
read as; compare an attribute of its elements instead, as `roaster.coffees.name==Geisha` does.

### Operators

- **`==` and `!=`** compare a string to its argument as a pattern, ignoring the case, where `*` stands for any
  characters as the `%` of SQL does, such as `name==*geisha*`, and the `_` of SQL for a single one, such as
  `name==Ge_sha`. The pattern is lowered as the database lowers the property, so that the same filter means the same
  wherever the application runs. A string an attribute converter stores as another text, such as an encoded one, is
  compared exactly instead, its column holding nothing a pattern could match. Anything else is compared to the very
  value its argument spells, `==null` matching the entities having no such value and `!=null` those having one.
- **`=gt=`, `=ge=`, `=lt=` and `=le=`**, also written `>`, `>=`, `<` and `<=`, compare a property to the very value
  its argument spells, dates and times included: `packedAt=gt=2024-01-01T10:00:00` matches what was packed strictly
  after that instant. An enumeration is compared in the order its constants are declared in, whatever its column holds,
  where a sort follows the column and is alphabetical when it holds their names. A number an attribute converter stores
  as text is compared as that text.
- **`=in=` and `=out=`** compare a property to a list of exact values, no pattern involved, such as
  `origin=in=(Ethiopia,Panama)`. An empty list matches nothing, and an empty exclusion everything. A `null` in a list
  matches the entities having no such value.
- **`=null=` and `=notnull=`** take no argument and match the entities having no such value, or one, as `==null`
  and `!=null` do. What is behind an association the entity does not have is no value either, so that
  `roaster.name==null` matches the entities having no roaster, along with those whose roaster has no name. Behind a
  collection, the value is the one of an element: `notes.flavour==null` matches the entities having a note without
  flavour, not those having no note. A collection of basic values has no value when it is empty: `certifications==null`
  matches the entities holding no certification, and `certifications!=null` those holding one.

The entities having no value match neither `!=` nor an `=out=` whose list is not empty, whether it holds a `null` or
not: `decafLabel!=Swiss` leaves out the coffees without a label, which `decafLabel!=Swiss,decafLabel==null` finds as
well. On a collection, both match as soon as one element differs: `notes.flavour!=Citrus` finds a coffee having a citrus
and a floral note, but none without any note.

A text held in a column of fixed length is compared without the spaces padding it, as long as its attribute is mapped to
such a column, with `@JdbcTypeCode(SqlTypes.CHAR)` or `SqlTypes.NCHAR`. Hibernate takes any other one for an ordinary
string, the padding being part of it on H2, SQL Server and Oracle, where `code==AB*` finds it, but not `code==AB`.
Oracle still orders the text along with its padding, `code=gt=AB` finding `AB` as well.

Conditions are combined with `;` (and), `,` (or) and parentheses, as the RSQL specification describes.

### Arguments

An argument is read as the very type of the property it is compared to, the one the entity sets for it when a generic
superclass declares it, as an identifier often is:

- **A string**, a boolean spelled `true` or `false` whatever its case, a single character, a `byte`, a `short`, an
  `int`, a `long`, a `float`, a `double`, a `BigInteger` or a `BigDecimal`.
- **A constant of an enumeration**, by its very name, such as `roast==LIGHT`.
- **A `UUID`**, written in its canonical form.
- **A `java.time` value** in its ISO 8601 form: an `Instant` as `2024-01-01T10:00:00Z`, a `LocalDate` as
  `2024-01-01`, a `LocalDateTime` as `2024-01-01T10:00:00`, a `LocalTime` as `10:00:00`, an `OffsetDateTime`,
  an `OffsetTime` or a `ZonedDateTime` with their offset, a `Year` as `2024` and a `Duration` as `PT1H30M`. A time may
  leave out its seconds, `2024-01-01T10:00` being ten o'clock, but for an `Instant`.
- **A legacy date**: a `java.util.Date` written as `2024-01-01` or `2024-01-01T10:00:00`, in the time zone of the
  server, and a `java.sql` date, time or timestamp as its own `valueOf` reads it.
- **A value type of the application** exposing a static `valueOf(String)` method, the convention the JDK value
  types follow; teach the dialect any other one, see [Extending the dialect](#extending-the-dialect).

A time written with more digits than the database is sent is cut rather than rounded, so that the last nanosecond of a
day, `23:59:59.999999999`, is never compared as midnight. A `LocalTime` is sent in milliseconds, a date and time in
microseconds to PostgreSQL and MySQL, and in steps of 100 nanoseconds to SQL Server.

The `null` literal, whatever its case, stands for the absence of a value rather than for the text `null`, so that
`decafLabel==null` matches the entities having none.

### Queries

An RSQL query is translated into a `Criteria` of the base library, which the repository applies exactly as one
written by hand: a cursor query checks its ordering keys the same way, refusing a nullable one before the first page
is read. A search or a count left joins each association once, however many comparisons reach through it, so that an
entity with no associated row still matches the other alternatives of an OR, such as
`roaster.name=="Kaldi Roasting",origin==Ethiopia` for a coffee from Ethiopia having no roaster.

A collection, such as the one of `notes.flavour==Citrus`, is looked up in a correlated `exists` subquery rather than
joined by the query itself. An entity with several matching children is therefore returned and counted once, without
the `distinct` PostgreSQL and Oracle refuse to order on a joined attribute. Each comparison has a subquery of its own,
so that two of them reaching through the same collection are satisfied by two different elements, as
`notes.flavour==Citrus;notes.flavour==Floral` is by a coffee having both. An association leading to a single
collection, as in `roaster.coffees.origin==Panama`, is joined in that subquery too: all the coffees of a roaster lead
to the same collection, which would otherwise be read again for each of them until a page is full. Next to an
alternative reaching through a collection, the other ones of an OR have their associations joined in a subquery as
well, which a database can evaluate along with that of the collection.

### Refused as a bad request

A malformed expression raises the `RSQLParserException` of the parser, and everything below an
`IllegalArgumentException`, both before any statement is issued: they are mistakes of the API consumer, to be
answered with a `400 Bad Request` rather than with a `500`, a stack overflow, a multi-second bind or a silently
wrong result. Neither their messages nor those of their causes repeat more than a few hundred characters of what was
sent.

- **A selector that is not searchable**, that names an attribute the entity does not have, that reaches through an
  attribute having none, such as `name.origin`, or that is longer than 500 characters.
- **A selector nested over more than 10 attributes**, as a sort refuses one: associations leading back to the entity,
  as in `roaster.coffees.roaster.coffees.name`, would otherwise let a consumer repeat them until the joins of a few
  kilobytes of selector exhaust the memory of the application.
- **An operator the dialect does not hold**, which its parser refuses while the query is parsed.
- **An argument its property cannot be read as**, such as `strength==strong`, `organic==yes`, which would otherwise
  be read as `false`, `roast==light`, a constant being named as it is declared, or an argument of a type no value is
  read as, such as a `Calendar` or a `byte[]`.
- **An argument the mapping of its property cannot hold**, such as a string an attribute converter stores as the
  number it spells, which Hibernate would otherwise refuse while binding the statement.
- **An argument the database in use does not hold**, which would otherwise fail the statement: on SQL Server, a number
  with more than 38 digits before its decimal point, such as `price=lt=1e38`, or a pattern of more than 4,000
  characters, each `[` counting for three; on Oracle, a number with more than 126 such digits or closer to zero than
  `1e-130`, or a text of more than 32,767 bytes.
- **A date or time argument written otherwise than described above**, so that `2024-02-30` is refused rather than read
  as March 1st, the `2024-01-01T10:00` of a `java.util.Date` rather than silently read as midnight, and a year of more
  than four digits, such as `300000-01-01`, rather than refused by PostgreSQL once executing the statement. A `Duration`
  longer than the nanoseconds of a `long` is refused for the same reason, and so is an offset beyond 14 hours, which no
  time zone has today and SQL Server does not hold.
- **A comparison ordering a property nothing orders**, such as `roaster=gt=null` on an association, or one on an
  embeddable of several attributes, even when its class is `Comparable`: no database knows that order.
- **A collection of entities or embeddables compared as a whole**, `null` included, such as `roaster.coffees==null`.
- **An expression naming more than 100 attributes**, unless the dialect allows another number of them, since a few
  kilobytes are enough to send thousands of comparisons. An attribute counts one, and four times as much for each
  collection its selector goes through before it: `roaster.name==Kaldi` counts 2 and `notes.flavour==Citrus` 5, as does
  `certifications==Organic`, whose elements are compared. A comparison counts once however many arguments it has, so
  that `origin=in=(Ethiopia,Panama)` counts 1 where `origin==Ethiopia,origin==Panama` counts 2. An association compared
  as a whole, such as `notes.coffee==null`, and an operator of your own count four times as much once they reach
  through something, and so does `roaster==null` where the roaster has to be looked up, as one that may be softly
  deleted.
- **An expression holding more than 2,000 arguments**, one ordering an enumeration counting for each of its constants,
  which the statement lists. Each of them is a parameter of the statement, of which SQL Server takes 2,100 at most, those
  of the page and of your own conditions included, while Oracle takes seconds to bind 10,000.
- **An expression holding more than 500,000 characters**, since the parser takes seconds to read a single argument of a
  few megabytes.
- **An expression nesting its parentheses deeper than `RsqlDialect.MAX_NESTING_DEPTH`** levels, refused
  before the parser recurses into them, since a few kilobytes of parentheses are otherwise enough to overflow the
  stack of the parser, of the translation and of the persistence provider alike.
- **A string pattern holding more than `RsqlComparison.MAX_WILDCARDS` wildcards**, `*` or `%`, not counting those
  ending it, such as `name==*e*e*e*e*x`, which can take H2 seconds to match against a single value. The limit was chosen
  for H2 and values of about 255 characters: the time it takes grows with the cube of their length, so that the same
  letter repeated 1,000 times still takes it a second or two with three wildcards, and 2,000 times ten or more. The other
  databases match such a value at once.
- **A pattern matched against a string not held as text**, such as a `@Lob` one, which Hibernate would otherwise refuse
  to lower for the comparison, **or held as another text** by an attribute converter, which it would never match.
- **A large object compared to anything but `null`, or ordered at all**, such as a `@Lob` string in
  `description=in=(Floral)`: PostgreSQL would compare the numbers of the objects rather than their text, and keep one more
  for each argument, while Oracle would fail the statement.
- **A decimal argument whose scale lies beyond `ArgumentParser.MAX_DECIMAL_SCALE`**, negative or positive, such as
  `price=lt=1e30000000`, which takes a few bytes to send but seconds for the database to bind, and **a decimal or
  integer argument written with more than `ArgumentParser.MAX_DECIMAL_LENGTH` characters**, whose digits take the
  JDK seconds to parse by the hundred thousand.
- **A `float` or `double` argument that is no finite number**, whether it spells `NaN` or `Infinity` or overflows
  into one, such as `price=gt=1e400`, which would otherwise be compared as the infinity it was silently read as,
  matching nothing wherever the database holds one at all and failing the statement where none does.
- **An argument holding a NUL character**, which PostgreSQL would otherwise refuse once executing the statement.
- **A deletion looking for an element of a collection it empties first**, such as `certifications==Organic`, see
  [below](#combining-with-typed-queries).

Hibernate ORM keeps the plans of the last 2,048 queries, those of the filters included. A list of another length is
another query, and a search with one of 2,000 arguments leaves about 2 MB there, so that a few hundred filters within
all these limits can fill the memory of an application. Lower `hibernate.query.plan_cache_max_size`, to 128 for
instance, when the filters come from consumers the application does not trust.

## Combining with typed queries

`toSearchCriteria(String)` translates an RSQL query into that very `Criteria`, a blank or `null` one matching every
entity, so that a repository method can combine it with a `Restriction` or criteria of its own, such as a scope the
API consumers must not escape:

```java
public PaginationResult<CoffeeEntity> searchFromOrigin(String origin, String rsql, Pageable pageable) {
    return search(Restriction.equal(CoffeeEntity_.origin, origin), toSearchCriteria(rsql), pageable);
}
```

These criteria left join the associations on the query, as `search(String, Pageable)` does, which only suits a search,
a cursor or a count. Restrict a deletion or a query taking a lock with `toCriteria(Node)` instead, as in
`deleteAll(toCriteria(parse(rsql)))`, `parse(String)` refusing a blank query. Its criteria join nothing: the comparisons
reaching through an association are evaluated in an `exists` subquery as well, a single one for those combined by the
same operator.

MySQL refuses a deletion or an update reading the table it changes, as one reaching through an association or a
collection does. Hibernate ORM works around it when it uses its `MySQLDialect`, which `hibernate.dialect` has to name if
MySQL is reached with the driver of MariaDB.

On any database, **a deletion looking for an element of a collection of the deleted entities is refused** when that
collection is held in a table of its own, be it an element collection or an association with a join table, as
`certifications==Organic` does. Hibernate ORM empties these tables for the matching entities first, and would then find
none of them to delete: they would stay, without what their collections held. Load the entities and delete them one by
one, as `deleteAll(search(rsql))` does, or map the collection with `@OnDelete(action = OnDeleteAction.CASCADE)`, whose
rows Hibernate ORM leaves to the database. What Hibernate ORM gets right is not refused:

- the coffees which hold no certification, with `certifications==null`
- the tasting notes of the organic coffees, whose certifications stay, with `coffee.certifications==Organic`
- entities held in several tables, when they belong to a subclass, are softly deleted or lie in PostgreSQL, since
  Hibernate ORM lists them before it empties anything

A filter only notices what its query names. **Never delete by its negation**, nor by a `@Formula` or an operator of your
own reading such a collection from another property, which would lose its elements without a word. An operator of your own
comparing the collection itself is refused, whatever it looks for.

## Extending the dialect

`RsqlDialect` is the RSQL a repository accepts: the comparison operators its queries may use, the predicate each of
them builds, how the arguments of a comparison are read and how many attributes a query may name. It is immutable,
each `with` method returning a new one, and `rsqlDialect()` is the hook handing it over to the parsing and the
translation of every query:

```java
private static final ComparisonOperator LIKE = new ComparisonOperator("=like=", Arity.nary(1));

private static final RsqlDialect DIALECT = RsqlDialect.DEFAULT
        // A pattern matched without ignoring the case, its wildcards staying limited
        .withOperator(LIKE, comparison -> comparison.criteriaBuilder()
                .like(comparison.path(), comparison.pattern(comparison.arguments().get(0))))
        // A value type of the application, which no valueOf(String) reads
        .withArgumentType(Money.class, Money::parse)
        // An operator the API consumers are not offered
        .withoutOperator(RSQLOperators.NOT_IN)
        // The number of attributes a query may name, 100 by default
        .withMaxAttributes(20);

@Override
protected RsqlDialect rsqlDialect() {
    return DIALECT;
}
```

The `RsqlComparison` a `ComparisonPredicate` is given holds everything the predicate is built from: the criteria
builder, the query the predicate belongs to, the path of the compared property, its type, the arguments as the
consumer sent them and the values they are read as. The property is navigated and the arguments are read on demand,
so that an operator comparing something else, such as the size of the collection its `parent()` and `attribute()`
name, is free to do so. Once it reaches through an association or a collection, a comparison of your own operator is
evaluated in a subquery it shares with no other one, so that whatever it joins restricts nothing else. What is behind
an association the entity does not have is null there too, which an operator of yours building an `is null` or negating
a subquery matches. Building a `like` through `pattern(String)` keeps the limit on the wildcards a pattern may hold and
escapes the bracket SQL Server would start a set of characters with, and `unsupported()` refuses a comparison as the bad
request it is.

The parser of the dialect accepts exactly its operators, so that one it does not know is refused while the query is
parsed. Registering an argument type leaves the reading of every other one untouched, along with the checks applying
to any argument; replacing the parser as a whole, with `withArgumentParser`, gives up the refusals documented above,
which a parser of your own would have to apply as well. Whatever a parser gives back is checked to be a value of the
very type it was asked to read, rather than compared to the property as it comes.

## Filtering without a repository

Everything above but the resolution of the selectors against `searchableProperties()` lives in the
`com.chavaillaz.jakarta.persistence.rsql` package, which depends on nothing but the RSQL parser, the criteria API
and Hibernate. `RsqlFilter` resolves a parsed query against the metamodel of an entity and builds its predicate on
whichever root it is given, so that the very same filtering applies to a criteria query, a count, a deletion or a
specification of a framework of your own:

```java
Node node = RsqlDialect.DEFAULT.parse("origin==Ethiopia;notes.flavour==Citrus");
RsqlFilter<CoffeeEntity> filter = RsqlFilter.of(node, CoffeeEntity.class, entityManager.getMetamodel());

CriteriaQuery<CoffeeEntity> query = criteriaBuilder.createQuery(CoffeeEntity.class);
Root<CoffeeEntity> root = query.from(CoffeeEntity.class);
query.where(filter.toPredicate(criteriaBuilder, query, root));
```

A query which neither takes a lock nor updates or deletes anything can be restricted with `toJoinedPredicate`
instead. It matches the very same entities, but left joins the associations on that root, as a search or a count of a
repository does, rather than reading the entity again in a subquery.

Pass a dialect and the resolution of the selectors into entity attribute paths to the five argument overload, which
is what `AbstractRsqlRepository` does with the searchable properties of a repository. A resolution refuses a
selector no property exposes by raising an `IllegalArgumentException` or by returning `null`, as the lookup of a map
of properties does.

## Contributing

A feature request or a bug report is welcome as an issue, and a change as a pull request from a fork.

The build needs **JDK 21 or later** and Maven 3.9 or later, and says so on an older one. Its tests run on H2 in
memory, and on PostgreSQL, SQL Server or Oracle once `-Ddatabase=postgresql`, `sqlserver` or `oracle` names one,
which [Testcontainers](https://java.testcontainers.org) then starts in a container, Docker running. Everything the
build checks runs with:

```shell
mvn verify
```

A change is ready once that passes, which takes:

- **Tests covering it.** They assert with [AssertJ](https://assertj.github.io/doc/), and each is named by a
  phrase saying what the library does, continuing the name of its class in the report (its `@DisplayName`). A
  test still running after a minute fails, rather than leaving the build hung on it.
- **Imports in order**, which Checkstyle verifies (see [checkstyle.xml](checkstyle.xml)): the static ones,
  then those of `java`, `javax` and `jakarta`, then those of third parties, then those of `com.chavaillaz`,
  each group sorted alphabetically and separated from the next by a blank line, with no star import and none
  left unused.
- **No compiler warning.** Every check of the compiler is on (`-Xlint:all`), and a warning fails the build,
  on JDK 21 as on any later one, whose compiler adds checks of its own.

Every pull request, and every push to `master`, is built that way on Java 21 and on every later long-term
support version, with the coverage of the tests measured, and failing once they cover less than 80% of the lines
or of the branches of the library: `mvn clean -Pcoverage verify` writes the same report to `target/site/jacoco`,
the `clean` keeping the data of an earlier build out of it. The [databases](.github/workflows/databases.yml)
workflow runs the tests on PostgreSQL, SQL Server and Oracle too, and on H2 with the earliest version of Hibernate ORM
the library requires.

### Releasing

A release is made by the maintainer, from a clean working tree of `master` as it is on GitHub, or of the branch
of an earlier version (such as `2.2.x`): `sh release.sh` asks for the version, offering the one the POM builds
and asking twice for any other, sets it in the POM, and pushes that commit as a tag of the same name. If
anything stops it before that push, the branch and the tags stay as they were. `master` moves to the next minor
version, such as `2.2.0-SNAPSHOT` after `2.1.0`, and the branch of an earlier version to the next patch, such as
`2.2.2-SNAPSHOT` after `2.2.1`, unless it builds a later one already, in a commit of its own to push before the
next release: Maven sorts the snapshot of a version before its release.
Publishing a GitHub release for that tag then starts the [workflow](.github/workflows/maven-publish.yml)
building, signing and publishing the artifacts to Maven Central, and publishing the JAR to GitHub Packages. The
same workflow publishes the snapshot of `master` to GitHub Packages once the code quality checks pass on a push,
and can be run by hand on a branch to publish the snapshot of that branch.

## License

This project is under Apache 2.0 License.
