package com.example

import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.http.content.staticResources
import io.ktor.server.request.receive
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.html.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File

object Items : Table() {
    val id = integer("id").autoIncrement()
    val name = varchar("name", 50)
    val price = integer("price")
    val stock = integer("stock")
    val ownerId = integer("owner_id").references(ExposedUserService.Users.id).nullable()
    override val primaryKey = PrimaryKey(id)
}

object Orders : Table() {
    val id = integer("id").autoIncrement()
    val userId = integer("user_id").references(ExposedUserService.Users.id)
    val itemId = integer("item_id").references(Items.id)
    override val primaryKey = PrimaryKey(id)
}

object Carts : Table() {
    val id = integer("id").autoIncrement()
    val userId = integer("user_id").references(ExposedUserService.Users.id)
    val itemId = integer("item_id").references(Items.id)
    val quantity = integer("quantity").default(1)
    override val primaryKey = PrimaryKey(id)
}

private const val USER_COOKIE_KEY = "rawshopping_user_id"
private const val ADMIN_LOGIN_ID = "admin"

private fun String.escapeJs(): String =
    replace("\\", "\\\\").replace("'", "\\'").replace("\n", "")

private suspend fun io.ktor.server.application.ApplicationCall.currentUser(userService: ExposedUserService): UserAccount? {
    val userId = request.cookies[USER_COOKIE_KEY]?.toIntOrNull() ?: return null
    return userService.findById(userId)
}

private fun UserAccount.isAdmin(): Boolean = loginId == ADMIN_LOGIN_ID
private fun itemsNoticeRedirect(message: String): String = "/items?notice=${message.encodeURLParameter()}"

private fun kotlinx.html.BODY.navBar(currentUser: UserAccount?) {
    div {
        a(href = "/items") { +"상품 목록" }
        +" | "
        a(href = "/signup") { +"회원가입" }
        +" | "
        a(href = "/login") { +"로그인" }
        +" | "
        a(href = "/items/new") { +"상품 등록" }
        +" | "
        a(href = "/cart") { +"장바구니" }
        +" | "
        a(href = "/orders") { +"주문 내역" }
    }

    if (currentUser != null) {
        p { +"현재 로그인: ${currentUser.name} (${currentUser.loginId})" }
        form(action = "/logout", method = FormMethod.post) {
            submitInput { value = "로그아웃" }
        }
    }

    hr {}
}

suspend fun Application.configureExposed() {
    val dbFolder = File("src/main/resources/database")
    if (!dbFolder.exists()) {
        dbFolder.mkdirs()
    }

    val database = Database.connect("jdbc:sqlite:src/main/resources/database/shop.db", "org.sqlite.JDBC")
    val itemService = ItemService(database)
    val userService = ExposedUserService(database)

    userService.createSchema()

    val adminAccount = userService.verifyLogin(ADMIN_LOGIN_ID, "admin1234")
        ?: run {
            userService.createAccount(ADMIN_LOGIN_ID, "admin1234", "관리자", 30)
            userService.verifyLogin(ADMIN_LOGIN_ID, "admin1234")
        }

    transaction(database) {
        addLogger(StdOutSqlLogger)
        SchemaUtils.createMissingTablesAndColumns(Items, Orders, Carts)

        if (Items.selectAll().count() == 0L) {
            val adminId = adminAccount?.id ?: 1
            Items.insert {
                it[name] = "맥북 프로 16인치"
                it[price] = 3500000
                it[stock] = 5
                it[ownerId] = adminId
            }
            Items.insert {
                it[name] = "기계식 청축 키보드"
                it[price] = 120000
                it[stock] = 10
                it[ownerId] = adminId
            }
            Items.insert {
                it[name] = "품절된 마우스"
                it[price] = 50000
                it[stock] = 0
                it[ownerId] = adminId
            }
        }

        // 기존 데이터(초기 상품 포함) 중 등록자 미지정 상품은 admin 소유로 이관
        if (adminAccount != null) {
            Items.update({ Items.ownerId.isNull() }) {
                it[ownerId] = adminAccount.id
            }
        }
    }

    routing {
        staticResources("/", "static")

        get("/") {
            call.respondRedirect("/items")
        }

        get("/items") {
            val itemList = itemService.getAllItems()
            val currentUser = call.currentUser(userService)
            val notice = call.request.queryParameters["notice"]

            call.respondHtml {
                head {
                    title { +"상품 목록" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(currentUser)
                    h1 { +"상품 목록" }

                    if (!notice.isNullOrBlank()) {
                        script {
                            unsafe { +"alert('${notice.escapeJs()}');" }
                        }
                    }

                    table {
                        tr {
                            th { +"상품명" }
                            th { +"가격" }
                            th { +"재고" }
                            th { +"등록자" }
                            th { +"동작" }
                            th { +"관리" }
                        }

                        itemList.forEach { item ->
                            tr {
                                td { +item.name }
                                td { +"${item.price}원" }
                                td { +if (item.stock > 0) "${item.stock}개" else "품절" }
                                td {
                                    +item.ownerName
                                    br {}
                                    +item.ownerLoginId
                                }
                                td {
                                    if (currentUser != null && item.stock > 0) {
                                        form(action = "/buy", method = FormMethod.post) {
                                            hiddenInput(name = "itemId") { value = item.id.toString() }
                                            submitInput { value = "즉시 구매" }
                                        }
                                        form(action = "/cart/add", method = FormMethod.post) {
                                            hiddenInput(name = "itemId") { value = item.id.toString() }
                                            submitInput { value = "장바구니" }
                                        }
                                    }
                                }
                                td {
                                    if (currentUser != null && (currentUser.id == item.ownerId || currentUser.isAdmin())) {
                                        form(action = "/items/${item.id}/update", method = FormMethod.post) {
                                            style = "display:inline-block; margin-right:6px;"
                                            textInput(name = "name") {
                                                value = item.name
                                                attributes["style"] = "width:120px;"
                                            }
                                            numberInput(name = "price") {
                                                value = item.price.toString()
                                                attributes["style"] = "width:90px;"
                                            }
                                            submitInput { value = "수정" }
                                        }
                                        form(action = "/items/${item.id}/restock", method = FormMethod.post) {
                                            style = "display:inline-block; margin-right:6px;"
                                            numberInput(name = "amount") {
                                                placeholder = "재고"
                                                attributes["style"] = "width:80px;"
                                            }
                                            submitInput { value = "재고 채우기" }
                                        }
                                        form(action = "/items/${item.id}/delete", method = FormMethod.post) {
                                            style = "display:inline-block;"
                                            submitInput { value = "삭제" }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (currentUser == null) {
                        p { +"로그인하면 구매/장바구니/상품 등록 및 관리 기능을 사용할 수 있습니다." }
                    }
                }
            }
        }

        get("/signup") {
            val currentUser = call.currentUser(userService)
            call.respondHtml {
                head {
                    title { +"회원가입" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(currentUser)
                    h1 { +"회원가입" }
                    form(action = "/signup", method = FormMethod.post) {
                        textInput(name = "loginId") { placeholder = "로그인 아이디" }
                        textInput(name = "password") { placeholder = "비밀번호" }
                        textInput(name = "name") { placeholder = "이름" }
                        numberInput(name = "age") { placeholder = "나이" }
                        submitInput { value = "가입하기" }
                    }
                }
            }
        }

        post("/signup") {
            val params = call.receiveParameters()
            val loginId = params["loginId"]?.trim().orEmpty()
            val password = params["password"]?.trim().orEmpty()
            val name = params["name"]?.trim().orEmpty()
            val age = params["age"]?.toIntOrNull() ?: 0

            if (loginId.isBlank() || password.isBlank() || name.isBlank() || age <= 0) {
                call.respondRedirect("/signup?notice=입력값을 확인해 주세요")
                return@post
            }

            val id = userService.createAccount(loginId, password, name, age)
            if (id == null) {
                call.respondRedirect("/signup?notice=이미 사용 중인 아이디입니다")
                return@post
            }

            call.response.cookies.append(USER_COOKIE_KEY, id.toString(), path = "/")
            call.respondRedirect(itemsNoticeRedirect("회원가입과 로그인이 완료되었습니다"))
        }

        get("/login") {
            val currentUser = call.currentUser(userService)
            call.respondHtml {
                head {
                    title { +"로그인" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(currentUser)
                    h1 { +"로그인" }
                    form(action = "/login", method = FormMethod.post) {
                        textInput(name = "loginId") { placeholder = "로그인 아이디" }
                        textInput(name = "password") { placeholder = "비밀번호" }
                        submitInput { value = "로그인" }
                    }
                }
            }
        }

        post("/login") {
            val params = call.receiveParameters()
            val loginId = params["loginId"]?.trim().orEmpty()
            val password = params["password"]?.trim().orEmpty()
            val user = userService.verifyLogin(loginId, password)

            if (user == null) {
                call.respondRedirect("/login?notice=아이디 또는 비밀번호가 올바르지 않습니다")
                return@post
            }

            call.response.cookies.append(USER_COOKIE_KEY, user.id.toString(), path = "/")
            call.respondRedirect(itemsNoticeRedirect("로그인 성공"))
        }

        post("/logout") {
            call.response.cookies.append(USER_COOKIE_KEY, "", maxAge = 0, path = "/")
            call.respondRedirect(itemsNoticeRedirect("로그아웃 되었습니다"))
        }

        get("/items/new") {
            val user = call.currentUser(userService)
            if (user == null) {
                call.respondRedirect("/login")
                return@get
            }

            call.respondHtml {
                head {
                    title { +"상품 등록" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(user)
                    h1 { +"상품 등록" }
                    form(action = "/items", method = FormMethod.post) {
                        textInput(name = "name") { placeholder = "상품명" }
                        numberInput(name = "price") { placeholder = "가격" }
                        numberInput(name = "stock") { placeholder = "초기 재고" }
                        submitInput { value = "등록하기" }
                    }
                }
            }
        }

        post("/items") {
            val user = call.currentUser(userService)
            if (user == null) {
                call.respondRedirect("/login")
                return@post
            }

            val params = call.receiveParameters()
            val name = params["name"]?.trim().orEmpty()
            val price = params["price"]?.toIntOrNull() ?: 0
            val stock = params["stock"]?.toIntOrNull() ?: 0

            if (name.isBlank() || price <= 0 || stock < 0) {
                call.respondRedirect("/items/new")
                return@post
            }

            itemService.addItem(user.id, name, price, stock)
            call.respondRedirect(itemsNoticeRedirect("상품이 등록되었습니다"))
        }

        post("/items/{id}/update") {
            val user = call.currentUser(userService)
            val itemId = call.parameters["id"]?.toIntOrNull()
            if (user == null || itemId == null) {
                call.respondRedirect("/login")
                return@post
            }

            val params = call.receiveParameters()
            val name = params["name"]?.trim().orEmpty()
            val price = params["price"]?.toIntOrNull() ?: 0

            val ok = name.isNotBlank() && price > 0 && itemService.updateItemByOwner(user.id, itemId, name, price, user.isAdmin())
            val notice = if (ok) "상품 수정 완료" else "등록자 또는 관리자만 수정할 수 있습니다"
            call.respondRedirect(itemsNoticeRedirect(notice))
        }

        post("/items/{id}/restock") {
            val user = call.currentUser(userService)
            val itemId = call.parameters["id"]?.toIntOrNull()
            if (user == null || itemId == null) {
                call.respondRedirect("/login")
                return@post
            }

            val amount = call.receiveParameters()["amount"]?.toIntOrNull() ?: 0
            val ok = itemService.restockItemByOwner(user.id, itemId, amount, user.isAdmin())
            val notice = if (ok) "재고 채우기 완료" else "등록자 또는 관리자만 재고를 채울 수 있습니다"
            call.respondRedirect(itemsNoticeRedirect(notice))
        }

        post("/items/{id}/delete") {
            val user = call.currentUser(userService)
            val itemId = call.parameters["id"]?.toIntOrNull()
            if (user == null || itemId == null) {
                call.respondRedirect("/login")
                return@post
            }

            val ok = itemService.deleteItemByOwner(user.id, itemId, user.isAdmin())
            val notice = if (ok) "상품 삭제 완료" else "등록자 또는 관리자만 삭제할 수 있습니다"
            call.respondRedirect(itemsNoticeRedirect(notice))
        }

        post("/buy") {
            val user = call.currentUser(userService)
            val itemId = call.receiveParameters()["itemId"]?.toIntOrNull()
            if (user == null || itemId == null) {
                call.respondRedirect("/login")
                return@post
            }

            val isSuccess = itemService.buyItemWithUser(user.id, itemId)
            val notice = if (isSuccess) "구매가 완료되었습니다" else "재고가 부족하거나 오류가 발생했습니다"
            call.respondRedirect(itemsNoticeRedirect(notice))
        }

        post("/cart/add") {
            val user = call.currentUser(userService)
            val itemId = call.receiveParameters()["itemId"]?.toIntOrNull()
            if (user == null || itemId == null) {
                call.respondRedirect("/login")
                return@post
            }

            itemService.addToCart(user.id, itemId)
            call.respondRedirect(itemsNoticeRedirect("장바구니에 담았습니다"))
        }

        get("/cart") {
            val user = call.currentUser(userService)
            if (user == null) {
                call.respondRedirect("/login")
                return@get
            }

            val userCart = itemService.getCartItems(user.id)
            call.respondHtml {
                head {
                    title { +"장바구니" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(user)
                    h1 { +"장바구니" }

                    if (userCart.isEmpty()) {
                        p { +"장바구니가 비어 있습니다." }
                    } else {
                        table {
                            tr { th { +"상품명" }; th { +"수량" }; th { +"총 가격" } }
                            userCart.forEach { cartInfo ->
                                tr {
                                    td { +cartInfo.item.name }
                                    td { +"${cartInfo.quantity}개" }
                                    td { +"${cartInfo.item.price * cartInfo.quantity}원" }
                                }
                            }
                        }

                        form(action = "/checkout", method = FormMethod.post) {
                            submitInput { value = "전체 결제하기" }
                        }
                    }
                }
            }
        }

        post("/checkout") {
            val user = call.currentUser(userService)
            if (user == null) {
                call.respondRedirect("/login")
                return@post
            }

            val ok = itemService.checkoutCart(user.id)
            val notice = if (ok) "장바구니 결제가 완료되었습니다" else "재고가 부족하거나 장바구니가 비었습니다"
            call.respondRedirect(itemsNoticeRedirect(notice))
        }

        get("/orders") {
            val user = call.currentUser(userService)
            if (user == null) {
                call.respondRedirect("/login")
                return@get
            }

            val history = itemService.getOrderHistory(user.id)
            call.respondHtml {
                head {
                    title { +"주문 내역" }
                    styleLink("/styles.css")
                }
                body {
                    navBar(user)
                    h1 { +"주문 내역" }

                    if (history.isEmpty()) {
                        p { +"주문 내역이 없습니다." }
                    } else {
                        table {
                            tr { th { +"주문 번호" }; th { +"상품명" }; th { +"결제 금액" } }
                            history.forEach { record ->
                                tr {
                                    td { +record.orderId.toString() }
                                    td { +record.item.name }
                                    td { +"${record.item.price}원" }
                                }
                            }
                        }
                    }
                }
            }
        }

        // JSON API 유저 라우팅
        post("/users") {
            val user = call.receive<ExposedUser>()
            val generatedLoginId = "api_user_${System.currentTimeMillis()}"
            val id = userService.createAccount(generatedLoginId, "temp-password", user.name, user.age)
            if (id != null) call.respond(HttpStatusCode.Created, id)
            else call.respond(HttpStatusCode.BadRequest)
        }

        get("/users") {
            call.respond(HttpStatusCode.OK, userService.getAllUsers())
        }

        get("/users/{id}") {
            val id = call.parameters["id"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)
            val user = userService.read(id)
            if (user != null) call.respond(HttpStatusCode.OK, user)
            else call.respond(HttpStatusCode.NotFound)
        }
    }
}
