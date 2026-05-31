package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "receipts")
data class Receipt(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val transactionId: String,
    val provider: String, // "CBE" or "Telebirr"
    val senderName: String,
    val recipientName: String,
    val amount: Double,
    val currency: String = "ETB",
    val date: String,
    val verificationStatus: String, // VERIFIED, REJECTED, SUSPICIOUS, UNVERIFIED
    val securityRemarks: String,
    val isLegit: Boolean,
    val rawContent: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Dao
interface ReceiptDao {
    @Query("SELECT * FROM receipts ORDER BY timestamp DESC")
    fun getAllReceipts(): Flow<List<Receipt>>

    @Query("SELECT * FROM receipts WHERE transactionId = :txnId LIMIT 1")
    suspend fun getReceiptByTxnId(txnId: String): Receipt?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReceipt(receipt: Receipt)

    @Query("DELETE FROM receipts WHERE id = :id")
    suspend fun deleteReceiptById(id: Int)

    @Query("DELETE FROM receipts")
    suspend fun clearAllReceipts()
}

@Database(entities = [Receipt::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun receiptDao(): ReceiptDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "receipt_verifier_database"
                ).fallbackToDestructiveMigration().build()
                INSTANCE = instance
                instance
            }
        }
    }
}

class ReceiptRepository(private val receiptDao: ReceiptDao) {
    val allReceipts: Flow<List<Receipt>> = receiptDao.getAllReceipts()

    suspend fun getReceiptByTxnId(txnId: String): Receipt? {
        return receiptDao.getReceiptByTxnId(txnId)
    }

    suspend fun insert(receipt: Receipt) {
        receiptDao.insertReceipt(receipt)
    }

    suspend fun deleteById(id: Int) {
        receiptDao.deleteReceiptById(id)
    }

    suspend fun clearAll() {
        receiptDao.clearAllReceipts()
    }
}
