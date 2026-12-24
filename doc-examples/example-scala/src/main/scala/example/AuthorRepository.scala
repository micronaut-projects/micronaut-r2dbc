package example

import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.r2dbc.annotation.R2dbcRepository
import io.micronaut.data.repository.reactive.ReactiveStreamsCrudRepository
import jakarta.validation.constraints.NotNull
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@R2dbcRepository(dialect = Dialect.MYSQL) // <1>
trait AuthorRepository extends ReactiveStreamsCrudRepository[Author, java.lang.Long]:

  override def findById(@NotNull id: java.lang.Long): Mono[Author] // <2>

  override def findAll(): Flux[Author]
