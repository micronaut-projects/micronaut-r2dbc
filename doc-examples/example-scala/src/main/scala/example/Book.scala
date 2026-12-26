package example

import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.Relation
import io.micronaut.serde.annotation.Serdeable

@Serdeable
@MappedEntity
case class Book(
  title: String,
  pages: Int,
  @Relation(Relation.Kind.MANY_TO_ONE) author: Author,
  @Id @GeneratedValue id: Long = 0
)
