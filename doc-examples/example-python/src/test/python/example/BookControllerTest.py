from typing import Annotated

from jakarta.inject import Inject
from micronaut.data.r2dbc.operations import R2dbcOperations
from micronaut.http.annotation import Body, Get, Post, Put
from micronaut.http.client.annotation import Client
from micronaut.test.extensions.junit5.annotation import MicronautTest
from org.junit.jupiter.api import AfterEach, BeforeEach, Test
from reactor.core.publisher import Flux, Mono

from example.Author import Author
from example.AuthorRepository import AuthorRepository
from example.Book import Book
from example.BookRepository import BookRepository


@Client("/books")
class BookClient:
    @Get("/")
    def list(self) -> list[Book]: ...

    @Get("/{id}")
    def get(self, id: int) -> Book: ...

    @Post("/")
    def create(self, book: Annotated[Book, Body]) -> Book: ...

    @Put("/{id}")
    def update(self, id: int, book: Annotated[Book, Body]) -> Book: ...


# The MySQL container properties are supplied by example.support.MySqlTestConfigurer for the "mysql" environment
@MicronautTest(transactional=False, environments=["mysql"])
class BookControllerTest:

    bookClient: Annotated[BookClient, Inject]
    operations: Annotated[R2dbcOperations, Inject]
    authorRepository: Annotated[AuthorRepository, Inject]
    bookRepository: Annotated[BookRepository, Inject]

    @BeforeEach
    def setup_data(self):
        operations = self.operations
        authorRepository = self.authorRepository
        bookRepository = self.bookRepository
        # tag::programmatic-tx[]
        Mono.from_(operations.withTransaction(lambda status:
            Flux.from_(authorRepository.save(Author("Stephen King")))
                .flatMap(lambda author: bookRepository.saveAll([
                    Book("The Stand", 1000, author),
                    Book("The Shining", 400, author),
                ]))
                .thenMany(Flux.from_(authorRepository.save(Author("James Patterson"))))
                .flatMap(lambda author: bookRepository.save(Book("Along Came a Spider", 300, author)))
                .then()
        )).block()
        # end::programmatic-tx[]

        # tag::programmatic-tx-status[]
        Flux.from_(operations.withTransaction(lambda status:  # <1>
            Flux.from_(authorRepository.save(Author("Michael Crichton")))
                .flatMap(lambda author: operations.withTransaction(status, lambda s:  # <2>
                    bookRepository.saveAll([
                        Book("Jurassic Park", 300, author),
                        Book("Disclosure", 400, author),
                    ])))
        )).collectList().block()
        # end::programmatic-tx-status[]

    @AfterEach
    def cleanup(self):
        Flux.from_(self.bookRepository.deleteAll()).collectList().block()
        Flux.from_(self.authorRepository.deleteAll()).collectList().block()

    @Test
    def test_list_books(self):
        books = self.bookClient.list()
        assert len(books) == 5

    @Test
    def test_list_books_micronaut_data(self):
        books = self.bookClient.list()
        assert len(books) == 5

    @Test
    def test_create_book(self):
        author = self._book_named("The Stand").author

        created = self.bookClient.create(Book("Misery", 420, author))
        found = self.bookClient.get(created.id)
        assert found.title == "Misery"
        assert found.pages == 420
        assert found.author.name == "Stephen King"

    @Test
    def test_update_changes_the_book_of_the_path(self):
        book = self._book_named("Jurassic Park")
        other = self._book_named("Disclosure")

        # the ID in the body is that of another book
        self.bookClient.update(book.id, Book("Jurassic Park", 448, book.author, other.id))
        assert self.bookClient.get(book.id).pages == 448
        assert self.bookClient.get(other.id).title == "Disclosure"
        assert self.bookClient.get(other.id).pages == 400

    def _book_named(self, title: str) -> Book:
        return [book for book in self.bookClient.list() if book.title == title][0]
