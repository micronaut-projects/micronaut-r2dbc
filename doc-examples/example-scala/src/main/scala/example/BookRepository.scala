package example

import io.micronaut.data.annotation.Join
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.r2dbc.annotation.R2dbcRepository
import io.micronaut.data.repository.reactive.ReactiveStreamsCrudRepository
import jakarta.transaction.Transactional
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@R2dbcRepository(dialect = Dialect.MYSQL) // <1>
trait BookRepository extends ReactiveStreamsCrudRepository[Book, java.lang.Long]:

  @Join("author")
  override def findById(@NotNull id: java.lang.Long): Mono[Book] // <2>

  @Join("author")
  override def findAll(): Flux[Book]

  // tag::mandatory[]
  @Transactional(Transactional.TxType.MANDATORY)
  override def save[S <: Book](@Valid @NotNull entity: S): Publisher[S]

  @Transactional(Transactional.TxType.MANDATORY)
  override def saveAll[S <: Book](@Valid @NotNull entities: java.lang.Iterable[S]): Publisher[S]
  // end::mandatory[]
