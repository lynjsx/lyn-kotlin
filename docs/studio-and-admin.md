# Studio and Admin

## Lyn Studio

While you develop, http://127.0.0.1:8080/_lyn/studio shows the app from inside: pages, endpoints and server functions
with their guards, a graph of the components, the tables of the database, migrations, jobs, the schedule, mails, live
events, and the last requests with their queries. It answers this computer only, and in production there is none.

## Lyn Admin

`@Admin` on a function makes a panel at `/_lyn/admin`.

```kotlin
// ui/api/admin.lynk
private val stock = java.util.concurrent.ConcurrentHashMap(mapOf("Assam" to 10, "Sencha" to 8))

@Admin(group = "Shop", type = Admin.STATS, title = "Stock", order = 1)
fun stockNumbers() = mapOf("Teas" to stock.size, "Pieces" to stock.values.sum())

@Admin(group = "Shop", type = Admin.TABLE, title = "Teas", order = 2)
fun stockTable(search: String = "") = stock.filterKeys { search in it }.map { (name, pieces) -> mapOf("name" to name, "pieces" to pieces) }

@Admin(group = "Shop", type = Admin.FORM, title = "Restock", order = 3, fields = [
    Admin.Field(name = "tea", options = ["Assam", "Sencha"]),
    Admin.Field(name = "pieces", min = "1", max = "100"),
])
fun restock(tea: String, pieces: Int = 10): String {
    if (!stock.containsKey(tea)) fail(404, "There is no $tea.")
    return "$tea: ${stock.merge(tea, pieces) { a, b -> a + b }}"
}
```

The types are `STATS`, `TABLE`, `CHART`, `LOG`, `DETAIL`, `FORM`, `ACTION`, `IMPORT` and `CUSTOM`. Parameters become fields.
Without `@Route` or `@Rpc` such a function has no address of its own; only Lyn Admin calls it.

In production Lyn Admin is off until the app says who may open it. In `app/AppSetup.kt`, with a gate for the ability as in
[Signing in](auth-and-middleware.md):

```kotlin
// app/AppSetup.kt
package app

import dev.lyn.admin.AdminPanel
import dev.lyn.http.LynApp
import dev.lyn.kotlin.*

fun configure(app: LynApp) {
    app.use(LynApp.sessionMiddleware(null))
    Auth.gate("admin") { it.text("role") == "admin" }
    app.admin(AdminPanel.config().ability("admin").title("Tea shop"))
}
```

With `ability()` you have to sign in while developing too. Its **Docs** tab describes everything else: icons, forms, CSV import, roles and permissions.
