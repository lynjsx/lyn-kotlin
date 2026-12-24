# Signing in and permissions

```kotlin
// app/AppSetup.kt
package app

import dev.lyn.Permissions
import dev.lyn.http.LynApp
import dev.lyn.http.LynResponse
import dev.lyn.kotlin.*

fun configure(app: LynApp) {
    // Reads the cookie that Auth.signIn() sets. APP_KEY in .env signs it
    app.use(LynApp.sessionMiddleware(null))

    Db.run("CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, name TEXT, email TEXT UNIQUE, password TEXT, role TEXT)")
    if (Db.first("SELECT id FROM users") == null) for ((name, role) in listOf("Ada" to "admin", "Bo" to "member"))
        Db.insert("users", "name" to name, "email" to "${name.lowercase()}@example.com", "password" to Auth.hashPassword("$name's password"), "role" to role)

    // Who has an ability: for @Auth("staff") and Auth.can("staff")
    Auth.gate("staff") { it.text("role") in listOf("admin", "editor") }

    // Which permissions a user has: for @Permission, permission="..." and isAllowed()
    Permissions.define("posts.delete", "Delete posts", "Posts", "")
    Permissions.resolveUsing { user -> if ((user as? Map<*, *>)?.get("role") == "admin") listOf("posts.*") else emptyList() }

    app.middleware("office-hours") { req, next ->
        if (req.header("x-closed") != null) LynResponse.text("We are closed", 503) else next.apply(req)
    }
}
```

```kotlin
// ui/pages/login.lynk
@Rpc
@Public
@RateLimit(10)
fun signIn(email: String, password: String) {
    // It takes as long for an address that has no account
    val user = Auth.attempt(email, password) ?: fail(401, "Wrong address or password.")
    Auth.signIn(user)
}

@Rpc
@Public
fun signOut() { Auth.signOut() }

@Page("/login")
fun Login(): LynNode {
    var email by state("")
    var password by state("")
    var problem by state("")
    val next = Page.query("next", "/account")

    fun enter() {
        try {
            signIn(email, password)
            Browser.navigate(next, reload = true)
        } catch (e: Exception) {
            problem = e.message ?: ""
        }
    }

    return (
        <form onSubmit={{ enter() }}>
            <input type="email" value={email} onInput={{ e -> email = e.target.value }} aria-label="Email" />
            <input type="password" value={password} onInput={{ e -> password = e.target.value }} aria-label="Password" />
            <button>Sign in</button>
            <p class="problem">{problem}</p>
        </form>
    )
}
```

```kotlin
// ui/pages/account.lynk
@Rpc
@Permission("posts.delete")
fun deletePost(id: Int): String = "Post $id is gone."

@Rpc
@Auth("staff")
fun publish(id: Int): String = "Post $id is out."

@Page("/account")
@Auth
@Middleware("office-hours")
fun Account(): LynNode {
    var said by state("")
    return (
        <main>
            <h1>{Auth.user()?.text("name")}</h1>
            <div permission="posts.delete"><button onClick={{ said = deletePost(1) }}>Delete post 1</button></div>
            <p>{said}</p>
        </main>
    )
}
```

## Guards

| | Who gets through |
| --- | --- |
| `@Public` | Everybody |
| `@Auth` | Who is signed in |
| `@Auth("staff")` | Who has the ability |
| `@Permission("posts.delete")` | Who has the permission; also `"posts.edit\|posts.manage"` |
| `@RateLimit(10, per = 60)` | At most 10 requests of one address in 60 seconds |
| `@Middleware("office-hours")` | What the middleware lets through |

They work on pages, layouts (for every page inside), endpoints and server functions. Without a sign-in the answer is 401.
With `"login_path": "/login"` in `lyn.json`, a page sends the visitor there instead, and `?next=` says where they
wanted to go. Who is signed in and lacks the right gets a 403.

**A button that isn't shown protects nothing.** Everybody can call a server function by its address. The guard on the
function is what counts; `permission="..."` and `isAllowed()` only tidy the page.

Guards are asked when a request comes from outside. A function that your own server code calls runs without them.

## Sessions

`Auth.signIn(user)` sets a cookie that is signed with `APP_KEY`, for 7 days. `Auth.signOut()` clears it and makes it
worthless. `Auth.user()` is the row of `users` without its password, read when the session was made. `Auth.hashPassword()`
is for passwords that people choose.

`LynAuth.revokeUserTokens(id, seconds)` ends all sessions of a user, as after a new password. For signing in with GitHub,
Google or Microsoft there is `LynOAuth`; it is part of the server that Lyn Kotlin shares with
[Lyn Java](https://github.com/lynjsx/lyn-java/blob/main/docs/auth-and-middleware.md), whose guide goes for it.
