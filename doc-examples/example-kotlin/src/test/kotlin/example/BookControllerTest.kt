package example

import io.micronaut.data.r2dbc.operations.R2dbcOperations
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Put
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import io.micronaut.transaction.reactive.ReactiveTransactionStatus
import io.r2dbc.spi.Connection
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.MySQLContainer
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import jakarta.inject.Inject
import org.testcontainers.utility.DockerImageName

@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BookControllerTest : TestPropertyProvider {
    @Inject
    lateinit var bookClient: BookClient
    var container: MySQLContainer<*>? = null

    @BeforeAll
    fun setupData(operations: R2dbcOperations, authorRepository: AuthorRepository, bookRepository: BookRepository) {
        // tag::programmatic-tx[]
        Mono.from(operations.withTransaction {
            Flux.from(authorRepository.save(Author("Stephen King")))
                    .flatMap { author: Author ->
                        bookRepository.saveAll(listOf(
                                Book("The Stand", 1000, author),
                                Book("The Shining", 400, author)
                        ))
                    }
                    .thenMany(Flux.from(authorRepository.save(Author("James Patterson"))))
                    .flatMap { author: Author -> bookRepository.save(Book("Along Came a Spider", 300, author)) }.then()
        }).block()
        // end::programmatic-tx[]

        // tag::programmatic-tx-status[]
        Flux.from(operations.withTransaction { status: ReactiveTransactionStatus<Connection> ->  // <1>
            Flux.from(authorRepository.save(Author("Michael Crichton")))
                    .flatMap { author: Author ->
                        operations.withTransaction(status) {   // <2>
                            bookRepository.saveAll(listOf(
                                    Book("Jurassic Park", 300, author),
                                    Book("Disclosure", 400, author)
                            ))
                        }
                    }
        }).collectList().block()
        // end::programmatic-tx-status[]
    }

    @AfterAll
    fun cleanup() {
        if (container != null) {
            container!!.stop()
        }
    }

    @Test
    fun testListBooks() {
        val list = bookClient.list()
        assertEquals(
                5,
                list.size
        )
    }

    @Test
    fun testListBooksMicronautData() {
        val list = bookClient.list()
        assertEquals(
                5,
                list.size
        )
    }

    @Test
    fun testCreateBook() {
        val author = bookNamed("The Stand").author

        val created = bookClient.create(Book("Misery", 420, author))
        try {
            val found = bookClient.get(created.id!!)
            assertEquals("Misery", found.title)
            assertEquals(420, found.pages)
            assertEquals("Stephen King", found.author.name)
        } finally {
            bookClient.delete(created.id!!)
        }
    }

    @Test
    fun testUpdateChangesTheBookOfThePath() {
        val book = bookNamed("Jurassic Park")
        val other = bookNamed("Disclosure")

        // the ID in the body is that of another book
        val changed = Book("Jurassic Park", 448, book.author)
        changed.id = other.id
        bookClient.update(book.id!!, changed)
        try {
            assertEquals(448, bookClient.get(book.id!!).pages)
            assertEquals("Disclosure", bookClient.get(other.id!!).title)
            assertEquals(400, bookClient.get(other.id!!).pages)
        } finally {
            bookClient.update(book.id!!, book)
            bookClient.update(other.id!!, other)
        }
    }

    private fun bookNamed(title: String): Book = bookClient.list().first { it.title == title }

    override fun getProperties(): Map<String, String> {
        container = MySQLContainer(DockerImageName.parse("mysql:8.4.5"))
        container!!.start()
        return mapOf(
                "datasources.default.url" to container!!.jdbcUrl,
                "datasources.default.username" to container!!.username,
                "datasources.default.password" to container!!.password,
                "datasources.default.database" to container!!.databaseName,
                "r2dbc.datasources.default.host" to container!!.host,
                "r2dbc.datasources.default.port" to container!!.firstMappedPort.toString(),
                "r2dbc.datasources.default.driver" to "mysql",
                "r2dbc.datasources.default.username" to container!!.username,
                "r2dbc.datasources.default.password" to container!!.password,
                "r2dbc.datasources.default.database" to container!!.databaseName,
                "r2dbc.datasources.default.options.tlsVersion" to "TLSv1.2"
        )
    }

    @Client("/books")
    interface BookClient {
        @Get("/")
        fun list(): List<Book>

        @Get("/{id}")
        fun get(id: Long): Book

        @Post("/")
        fun create(@Body book: Book): Book

        @Put("/{id}")
        fun update(id: Long, @Body book: Book): Book

        @Delete("/{id}")
        fun delete(id: Long)
    }

}
