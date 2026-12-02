package com.example.unimarket.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.unimarket.data.model.OrderStatus
import kotlinx.coroutines.flow.Flow

/**
 * Abstract class (bukan interface) agar [markPaid] bisa berisi beberapa query
 * dalam satu transaksi database.
 */
@Dao
abstract class OrderDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insert(order: OrderEntity): Long

    @Query("SELECT * FROM orders WHERE orderId = :orderId LIMIT 1")
    abstract suspend fun getByOrderId(orderId: String): OrderEntity?

    @Transaction
    @Query("SELECT * FROM orders WHERE orderId = :orderId LIMIT 1")
    abstract suspend fun getWithProduct(orderId: String): OrderWithProduct?

    @Transaction
    @Query("SELECT * FROM orders WHERE orderId = :orderId LIMIT 1")
    abstract fun observeWithProduct(orderId: String): Flow<OrderWithProduct?>

    /** Riwayat pembelian seorang pembeli, terbaru dulu. */
    @Transaction
    @Query("SELECT * FROM orders WHERE buyerId = :buyerId ORDER BY createdAt DESC, id DESC")
    abstract fun observeByBuyer(buyerId: Long): Flow<List<OrderWithProduct>>

    @Query("UPDATE orders SET redirectUrl = :redirectUrl WHERE orderId = :orderId")
    abstract suspend fun updateRedirectUrl(orderId: String, redirectUrl: String): Int

    @Query("UPDATE orders SET status = :status WHERE orderId = :orderId AND status = 'PENDING'")
    abstract suspend fun finishPendingOrder(orderId: String, status: OrderStatus): Int

    @Query("DELETE FROM orders WHERE orderId = :orderId")
    abstract suspend fun deleteByOrderId(orderId: String): Int

    @Query("""
        UPDATE products SET stock = MAX(0, stock - :quantity),
            status = CASE WHEN stock <= :quantity THEN 'TERJUAL' ELSE status END
        WHERE id = :productId
    """)
    protected abstract suspend fun deductStock(productId: Int, quantity: Int)

    /** Hanya transisi PENDING ke PAID yang mengurangi stok, termasuk saat dua refresh bersamaan. */
    @Transaction
    open suspend fun markPaid(order: OrderEntity): Boolean {
        if (finishPendingOrder(order.orderId, OrderStatus.PAID) == 0) return false
        deductStock(order.productId, order.quantity)
        return true
    }
}
