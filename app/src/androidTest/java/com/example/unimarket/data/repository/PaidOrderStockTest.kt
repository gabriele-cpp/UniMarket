package com.example.unimarket.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.unimarket.data.local.OrderEntity
import com.example.unimarket.data.model.OrderStatus
import com.example.unimarket.data.model.ProductStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PaidOrderStockTest {
    @Test
    fun duplicateSettlement_deductsOnlyPurchasedQuantityOnce() = runTest {
        val db = inMemoryDatabase()
        try {
            val seed = db.seedBasics()
            val id = db.insertProduct(seed.sellerId, "Buku")
            db.productDao().updateStockAndStatus(id, 5, ProductStatus.TERSEDIA)
            val order = OrderEntity(orderId = "UM-test", productId = id,
                buyerId = seed.buyerId, amount = 100_000L, quantity = 2)
            val orders = db.orderDao()
            orders.insert(order)

            assertTrue(orders.markPaid(order))
            assertFalse(orders.markPaid(order))
            assertEquals(0, orders.finishPendingOrder(order.orderId, OrderStatus.GAGAL))
            val product = db.productDao().getProductEntityById(id)!!
            assertEquals(3, product.stock)
            assertEquals(ProductStatus.TERSEDIA, product.status)
            assertEquals(OrderStatus.PAID, orders.getByOrderId(order.orderId)?.status)
        } finally {
            db.close()
        }
    }
}
