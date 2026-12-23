import { HttpClient } from "java:io.micronaut.http.client";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";
import { Author } from "./Author";
import { AuthorRepository } from "./AuthorRepository";

// The MySQL container properties are supplied by example.support.MySqlTestConfigurer for the "mysql" environment
@MicronautTest({ transactional: false, environments: ["mysql"] })
export class AuthorControllerTest {

    @Inject
    @Client("/authors")
    private client!: HttpClient;

    @Inject
    private repository!: AuthorRepository;

    @Test
    async testAuthorsAreSavedAndRead(): Promise<void> {
        const king = (await this.repository.save(new Author("Stephen King")))!;
        await this.repository.save(new Author("James Patterson"));
        Assertions.assertNotNull(king.id);

        const authors: { id: number, name: string }[] = JSON.parse((await this.client.retrieve("/"))!);
        Assertions.assertEquals("James Patterson,Stephen King", authors.map(author => author.name).sort().join());

        const author = JSON.parse((await this.client.retrieve(`/id?id=${king.id}`))!);
        Assertions.assertEquals("Stephen King", author.name);
        Assertions.assertEquals(String(king.id), String(author.id));
    }
}
