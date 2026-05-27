package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.security.MessageDigest

@Serializable
data class ExposedUser(val name: String, val age: Int, val id: Int = 0)
data class UserAccount(val id: Int, val loginId: String, val name: String, val age: Int)

// R2dbcDatabase 대신 일반 Database 사용
class ExposedUserService(val database: Database) {

    // SQLite 호환을 위해 일반 Table 클래스 상속 및 Int 사용
    object Users : Table() {
        val id = integer("id").autoIncrement()
        val loginId = varchar("login_id", length = 50).nullable()
        val passwordHash = varchar("password_hash", length = 64).nullable()
        val name = varchar("name", length = 50)
        val age = integer("age")

        override val primaryKey = PrimaryKey(id)
    }

    // Ktor 환경에서 안전하게 DB를 쓰기 위한 코루틴 함수 (스레드 블로킹 방지)
    private suspend fun <T> dbQuery(block: () -> T): T =
        withContext(Dispatchers.IO) {
            transaction(database) {
                block()
            }
        }

    suspend fun getAllUsers(): List<ExposedUser> = dbQuery {
        Users.selectAll().map {
            ExposedUser(it[Users.name], it[Users.age], it[Users.id])
        }
    }

    suspend fun createSchema() = dbQuery {
        SchemaUtils.createMissingTablesAndColumns(Users)
    }

    suspend fun create(user: ExposedUser): Int = dbQuery {
        val generatedLoginId = "user_${System.currentTimeMillis()}"
        val newRecord = Users.insert {
            it[loginId] = generatedLoginId
            it[passwordHash] = hashPassword("temp-password")
            it[name] = user.name
            it[age] = user.age
        }
        newRecord[Users.id]
    }

    suspend fun createAccount(loginId: String, password: String, name: String, age: Int): Int? = dbQuery {
        val exists = Users.selectAll().where { Users.loginId eq loginId }.singleOrNull()
        if (exists != null) return@dbQuery null

        val newRecord = Users.insert {
            it[Users.loginId] = loginId
            it[Users.passwordHash] = hashPassword(password)
            it[Users.name] = name
            it[Users.age] = age
        }
        newRecord[Users.id]
    }

    suspend fun verifyLogin(loginId: String, password: String): UserAccount? = dbQuery {
        Users.selectAll()
            .where { Users.loginId eq loginId }
            .map {
                Triple(
                    it[Users.id],
                    it[Users.passwordHash],
                    UserAccount(it[Users.id], it[Users.loginId] ?: "", it[Users.name], it[Users.age])
                )
            }
            .singleOrNull()
            ?.let { (_, storedHash, account) ->
                if (!storedHash.isNullOrBlank() && hashPassword(password) == storedHash) account else null
            }
    }

    suspend fun findById(id: Int): UserAccount? = dbQuery {
        Users.selectAll()
            .where { Users.id eq id }
            .map { UserAccount(it[Users.id], it[Users.loginId] ?: "", it[Users.name], it[Users.age]) }
            .singleOrNull()
    }

    suspend fun read(id: Int): ExposedUser? = dbQuery {
        Users.selectAll()
            .where { Users.id eq id }
            .map { ExposedUser(it[Users.name], it[Users.age], it[Users.id]) }
            .singleOrNull()
    }

    suspend fun update(id: Int, user: ExposedUser) = dbQuery {
        Users.update({ Users.id eq id }) {
            it[name] = user.name
            it[age] = user.age
        }
    }

    suspend fun delete(id: Int) = dbQuery {
        Users.deleteWhere { Users.id eq id }
    }

    private fun hashPassword(password: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(password.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}