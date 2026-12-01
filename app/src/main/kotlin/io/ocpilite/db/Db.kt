package io.ocpilite.db

import io.micronaut.context.annotation.Factory
import jakarta.inject.Singleton
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import javax.sql.DataSource

/**
 * Exposed sits on top of Micronaut's Hikari DataSource. Flyway (micronaut-flyway) migrates
 * that DataSource as soon as it is created, so the schema exists before any query runs.
 */
@Factory
class DbFactory {
    @Singleton
    fun database(dataSource: DataSource): Database = Database.connect(dataSource)
}

@Singleton
class Db(private val database: Database) {
    fun <T> tx(block: JdbcTransaction.() -> T): T = transaction(database) { block() }
}
