package example

import io.micronaut.data.r2dbc.operations.R2dbcOperations
import io.micronaut.http.annotation.Get
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

import java.util
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

class MySQL extends MySQLContainer[MySQL](DockerImageName.parse("mysql:8.4.5"))

@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BookControllerTest extends TestPropertyProvider:

  private val container = MySQL()

  @Inject
  var bookClient: BookClient = uninitialized

  @Inject
  var authorClient: AuthorClient = uninitialized

  @BeforeAll
  def setupData(
    operations: R2dbcOperations,
    authorRepository: AuthorRepository,
    bookRepository: BookRepository
  ): Unit =
    // tag::programmatic-tx[]
    Mono.from(operations.withTransaction(status =>
      Flux.from(authorRepository.save(Author("Stephen King")))
        .flatMap(author => bookRepository.saveAll(util.List.of(
          Book("The Stand", 1000, author),
          Book("The Shining", 400, author)
        )))
        .thenMany(Flux.from(authorRepository.save(Author("James Patterson"))))
        .flatMap(author => bookRepository.save(Book("Along Came a Spider", 300, author)))
        .`then`()
    )).block()
    // end::programmatic-tx[]

    // tag::programmatic-tx-status[]
    Flux.from(operations.withTransaction(status => // <1>
      Flux.from(authorRepository.save(Author("Michael Crichton")))
        .flatMap(author => operations.withTransaction(status, _ => // <2>
          bookRepository.saveAll(util.List.of(
            Book("Jurassic Park", 300, author),
            Book("Disclosure", 400, author)
          ))
        ))
    )).collectList().block()
    // end::programmatic-tx-status[]

  @AfterAll
  def cleanup(): Unit = container.stop()

  @Test
  def testListBooks(): Unit =
    assertEquals(5, bookClient.list().size)

  @Test
  def testListBooksMicronautData(): Unit =
    assertEquals(5, bookClient.list().size)

  @Test
  def testGetAuthor(): Unit =
    val authors = authorClient.all()

    assertEquals(Set("Stephen King", "James Patterson", "Michael Crichton"), authors.map(_.name).toSet)
    authors.foreach(author => assertEquals(author, authorClient.get(author.id)))

  override def getProperties: util.Map[String, String] =
    container.start()
    Map(
      "datasources.default.url" -> container.getJdbcUrl,
      "datasources.default.username" -> container.getUsername,
      "datasources.default.password" -> container.getPassword,
      "datasources.default.database" -> container.getDatabaseName,
      "datasources.default.driverClassName" -> container.getDriverClassName,
      "r2dbc.datasources.default.host" -> container.getHost,
      "r2dbc.datasources.default.port" -> container.getFirstMappedPort.toString,
      "r2dbc.datasources.default.driver" -> "mysql",
      "r2dbc.datasources.default.username" -> container.getUsername,
      "r2dbc.datasources.default.password" -> container.getPassword,
      "r2dbc.datasources.default.database" -> container.getDatabaseName,
      "r2dbc.datasources.default.options.tlsVersion" -> "TLSv1.2"
    ).asJava

@Client("/books")
trait BookClient:

  @Get("/")
  def list(): List[Book]

@Client("/authors")
trait AuthorClient:

  @Get
  def all(): List[Author]

  @Get("/id?id={id}")
  def get(id: Long): Author
