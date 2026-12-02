package com.example.unimarket.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface UserDao {
    /** ABORT: email duplikat melempar SQLiteConstraintException (karena unique index). */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertUser(user: UserEntity): Long

    @Transaction
    suspend fun saveLoginUser(user: UserEntity): UserEntity {
        val id = getOrInsertUser(user)
        val stored = requireNotNull(getUserById(id))
        val updated = user.copy(id = id, createdAt = stored.createdAt, phone = user.phone.ifBlank { stored.phone })
        updateUser(updated)
        return updated
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUserIfAbsent(user: UserEntity): Long

    @Transaction
    suspend fun getOrInsertUser(user: UserEntity): Long {
        getUserByEmail(user.email)?.let { return it.id }
        val id = insertUserIfAbsent(user)
        return if (id != -1L) id else requireNotNull(getUserByEmail(user.email)).id
    }

    @Update
    suspend fun updateUser(user: UserEntity)

    @Query("SELECT * FROM users WHERE id = :id LIMIT 1")
    suspend fun getUserById(id: Long): UserEntity?

    @Query("SELECT * FROM users WHERE id = :id LIMIT 1")
    fun observeUserById(id: Long): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE email = :email COLLATE NOCASE LIMIT 1")
    suspend fun getUserByEmail(email: String): UserEntity?

    @Query("SELECT * FROM users WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun getUserByName(name: String): UserEntity?

    @Query("SELECT COUNT(*) FROM users")
    suspend fun count(): Int
}
