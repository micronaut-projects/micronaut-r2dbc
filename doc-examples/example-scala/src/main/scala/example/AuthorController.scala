package example

import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@Controller("/authors")
class AuthorController(repository: AuthorRepository):

  @Get
  def all(): Flux[Author] = // <1>
    Flux.from(repository.findAll())

  @Get("/id")
  def get(id: Long): Mono[Author] = // <2>
    repository.findById(id)
