package example

import io.micronaut.core.util.CollectionUtils
import io.micronaut.data.r2dbc.operations.R2dbcOperations
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Put
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import spock.lang.Shared
import spock.lang.Specification

import jakarta.inject.Inject

@MicronautTest(transactional = false)
class BookControllerTest extends Specification implements TestPropertyProvider {

    static MySQLContainer container

    @Inject BookClient bookClient

    @Shared @Inject R2dbcOperations operations
    @Shared @Inject AuthorRepository authorRepository
    @Shared @Inject BookRepository bookRepository

    def setupSpec() {
        // tag::programmatic-tx[]
        Mono.from(operations.withTransaction(status ->
                Flux.from(authorRepository.save(new Author("Stephen King")))
                        .flatMap((author -> bookRepository.saveAll([
                                new Book("The Stand", 1000, author),
                                new Book("The Shining", 400, author)
                        ])))
                        .thenMany(Flux.from(authorRepository.save(new Author("James Patterson"))))
                        .flatMap((author ->
                                bookRepository.save(new Book("Along Came a Spider", 300, author))
                        )).then()
        )).block()
        // end::programmatic-tx[]

        // tag::programmatic-tx-status[]
        Flux.from(operations.withTransaction(status -> // <1>
                Flux.from(authorRepository.save(new Author("Michael Crichton")))
                        .flatMap((author -> operations.withTransaction(status, (s) -> // <2>
                                bookRepository.saveAll([
                                        new Book("Jurassic Park", 300, author),
                                        new Book("Disclosure", 400, author)
                                ]))))
        )).collectList().block()
        // end::programmatic-tx-status[]
    }

    def cleanupSpec() {
        container.stop()
    }

    void "test list books"() {
        when:
        List<Book> list = bookClient.list()

        then:
        list.size() == 5
    }

    void "test create book"() {
        given:
        Author author = bookNamed("The Stand").author

        when:
        Book created = bookClient.create(new Book("Misery", 420, author))
        Book found = bookClient.get(created.id)

        then:
        found.title == "Misery"
        found.pages == 420
        found.author.name == "Stephen King"

        cleanup:
        if (created != null) {
            bookClient.delete(created.id)
        }
    }

    void "test update changes the book of the path"() {
        given:
        Book book = bookNamed("Jurassic Park")
        Book other = bookNamed("Disclosure")

        when: "the ID in the body is that of another book"
        Book changed = new Book("Jurassic Park", 448, book.author)
        changed.id = other.id
        bookClient.update(book.id, changed)

        then:
        bookClient.get(book.id).pages == 448
        bookClient.get(other.id).title == "Disclosure"
        bookClient.get(other.id).pages == 400

        cleanup:
        bookClient.update(book.id, book)
        bookClient.update(other.id, other)
    }

    private Book bookNamed(String title) {
        bookClient.list().find { it.title == title }
    }

    @Override
    Map<String, String> getProperties() {
        container = new MySQLContainer<>(DockerImageName.parse("mysql:8.4.5"))
        container.start()
        return CollectionUtils.mapOf(
                "datasources.default.url", container.getJdbcUrl(),
                "datasources.default.username", container.getUsername(),
                "datasources.default.password", container.getPassword(),
                "datasources.default.database", container.getDatabaseName(),
                "r2dbc.datasources.default.host", container.getHost(),
                "r2dbc.datasources.default.port", container.getFirstMappedPort(),
                "r2dbc.datasources.default.driver", "mysql",
                "r2dbc.datasources.default.username", container.getUsername(),
                "r2dbc.datasources.default.password", container.getPassword(),
                "r2dbc.datasources.default.database", container.getDatabaseName(),
                "r2dbc.datasources.default.options.tlsVersion", "TLSv1.2"
        )
    }

    @Client("/books")
    static interface BookClient {
        @Get("/")
        List<Book> list()

        @Get("/{id}")
        Book get(Long id)

        @Post("/")
        Book create(@Body Book book)

        @Put("/{id}")
        Book update(Long id, @Body Book book)

        @Delete("/{id}")
        void delete(Long id)
    }
}
