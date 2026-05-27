package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

data class Item(
    val id: Int,
    val name: String,
    val price: Int,
    val stock: Int,
    val ownerId: Int = 0,
    val ownerName: String = "",
    val ownerLoginId: String = ""
)
data class CartItemInfo(val cartId: Int, val item: Item, val quantity: Int)
data class OrderHistoryInfo(val orderId: Int, val item: Item)

class ItemService(val database: Database) {
    // Ktor 코루틴용 트랜잭션
    private suspend fun <T> dbQuery(block: () -> T): T =
        withContext(Dispatchers.IO) {
            transaction(database) {
                block()
            }
        }

    // 모든 상품 목록 가져오기
    suspend fun getAllItems(): List<Item> = dbQuery {
        (Items leftJoin ExposedUserService.Users)
            .selectAll()
            .map {
                Item(
                    it[Items.id],
                    it[Items.name],
                    it[Items.price],
                    it[Items.stock],
                    it[Items.ownerId] ?: 0,
                    it.getOrNull(ExposedUserService.Users.name) ?: "미지정",
                    it.getOrNull(ExposedUserService.Users.loginId) ?: ""
                )
            }
    }

    // 상품 구매 처리 (재고 깎고 + 주문 내역 추가)
    suspend fun buyItemWithUser(userId: Int, itemId: Int): Boolean = dbQuery {
        // 1. 재고 확인
        val item = Items.selectAll().where { Items.id eq itemId }.singleOrNull()
        val currentStock = item?.get(Items.stock) ?: 0

        if (currentStock > 0) {
            // 2. 재고 -1 (🔥 여기서 it[Items.stock] 으로 고침! 🔥)
            Items.update({ Items.id eq itemId }) {
                it[Items.stock] = currentStock - 1
            }

            // 3. 주문 내역 추가
            Orders.insert {
                it[Orders.userId] = userId
                it[Orders.itemId] = itemId
            }
            true // 구매 성공
        } else {
            false // 재고 없음
        }
    }

    // 상품 추가 (관리자용)
    suspend fun addItem(ownerId: Int, name: String, price: Int, stock: Int) = dbQuery {
        Items.insert {
            it[Items.name] = name
            it[Items.price] = price
            it[Items.stock] = stock
            it[Items.ownerId] = ownerId
        }
    }

    suspend fun updateItemByOwner(ownerId: Int, itemId: Int, name: String, price: Int, isAdmin: Boolean): Boolean = dbQuery {
        val where = if (isAdmin) {
            { Items.id eq itemId }
        } else {
            { (Items.id eq itemId) and (Items.ownerId eq ownerId) }
        }

        Items.update(where) {
            it[Items.name] = name
            it[Items.price] = price
        } > 0
    }

    suspend fun deleteItemByOwner(ownerId: Int, itemId: Int, isAdmin: Boolean): Boolean = dbQuery {
        if (isAdmin) {
            Items.deleteWhere { Items.id eq itemId } > 0
        } else {
            Items.deleteWhere { (Items.id eq itemId) and (Items.ownerId eq ownerId) } > 0
        }
    }

    suspend fun restockItemByOwner(ownerId: Int, itemId: Int, amount: Int, isAdmin: Boolean): Boolean = dbQuery {
        if (amount <= 0) return@dbQuery false
        val target = if (isAdmin) {
            Items.selectAll().where { Items.id eq itemId }.singleOrNull()
        } else {
            Items.selectAll().where { (Items.id eq itemId) and (Items.ownerId eq ownerId) }.singleOrNull()
        } ?: return@dbQuery false
        val current = target[Items.stock]
        Items.update({ Items.id eq itemId }) {
            it[stock] = current + amount
        }
        true
    }

    // 장바구니 추가
    suspend fun addToCart(userId: Int, itemId: Int) = dbQuery {
        val existing = Carts.selectAll().where { (Carts.userId eq userId) and (Carts.itemId eq itemId) }.singleOrNull()
        if (existing != null) {
            val q = existing[Carts.quantity]
            Carts.update({ Carts.id eq existing[Carts.id] }) {
                it[quantity] = q + 1
            }
        } else {
            Carts.insert {
                it[Carts.userId] = userId
                it[Carts.itemId] = itemId
                it[Carts.quantity] = 1
            }
        }
    }

    // 트랜잭션 내부용으로 분리 (suspend 함수 문제 해결)
    private fun getCartItemsInternal(userId: Int): List<CartItemInfo> {
        return (Carts innerJoin Items)
            .selectAll()
            .where { Carts.userId eq userId }
            .map { row ->
                val item = Item(
                    id = row[Items.id],
                    name = row[Items.name],
                    price = row[Items.price],
                    stock = row[Items.stock],
                    ownerId = row[Items.ownerId] ?: 0
                )
                CartItemInfo(row[Carts.id], item, row[Carts.quantity])
            }
    }

    // 장바구니 목록 조회 (Items 테이블 조인)
    suspend fun getCartItems(userId: Int): List<CartItemInfo> = dbQuery {
        getCartItemsInternal(userId)
    }

    // 장바구니 결제 처리 (재고 검사 -> 구매 -> 장바구니 비우기)
    suspend fun checkoutCart(userId: Int): Boolean = dbQuery {
        val cartItems = getCartItemsInternal(userId)
        if (cartItems.isEmpty()) return@dbQuery false

        // 재고 검사
        val hasEnoughStock = cartItems.all { it.item.stock >= it.quantity }
        if (!hasEnoughStock) return@dbQuery false

        // 재고 차감 및 주문 내역 추가
        cartItems.forEach { cItem ->
            Items.update({ Items.id eq cItem.item.id }) {
                it[stock] = cItem.item.stock - cItem.quantity
            }
            // 수량만큼 주문 내역 추가
            repeat(cItem.quantity) {
                Orders.insert {
                    it[Orders.userId] = userId
                    it[Orders.itemId] = cItem.item.id
                }
            }
        }

        // 장바구니 비우기
        Carts.deleteWhere { Carts.userId eq userId }
        true
    }

    // 주문 내역 조회 (Orders 테이블과 Items 테이블 조인)
    suspend fun getOrderHistory(userId: Int): List<OrderHistoryInfo> = dbQuery {
        (Orders innerJoin Items)
            .selectAll()
            .where { Orders.userId eq userId }
            .map { row ->
                val item = Item(
                    id = row[Items.id],
                    name = row[Items.name],
                    price = row[Items.price],
                    stock = row[Items.stock],
                    ownerId = row[Items.ownerId] ?: 0
                )
                OrderHistoryInfo(row[Orders.id], item)
            }
    }
}