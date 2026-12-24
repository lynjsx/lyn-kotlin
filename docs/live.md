# Live pages

`live(channel, value)` is state that is loaded anew when the server says that the channel has news.

```kotlin
// ui/pages/index.lynk
private val said = java.util.concurrent.CopyOnWriteArrayList<String>()

@Rpc
@Public
fun lastWords(count: Int): List<String> = said.takeLast(count)

@Rpc
@Public
@RateLimit(30)
fun say(text: String) {
    val clean = text.trim().take(200)
    if (clean == "") fail(422, "Say something.")
    said.add(clean)
    liveNotify("chat")
}

@Page("/")
fun Chat(): LynNode {
    val words by live("chat", lastWords(20))
    var draft by state("")
    return (
        <main>
            <ul>{words.map { <li>{it}</li> }}</ul>
            <form onSubmit={{ say(draft); draft = "" }}>
                <input value={draft} onInput={{ e -> draft = e.target.value }} aria-label="Text" />
                <button>Say</button>
            </form>
        </main>
    )
}
```

The second argument is a call of an `@Rpc` function: the server runs it for the first drawing, and the browser asks for it
again after `liveNotify("chat")`. Its guards go for both.

The browser asks for news every 1.5 seconds while there are any and up to every 10 seconds when it is quiet. One request
is for all channels of a page.

Everybody may follow every channel until `app/AppSetup.kt` names the open ones:
`LiveHub.global().allow("chat", "orders:*")`. What `liveNotify(channel, payload)` sends along can be read by who follows
the channel, so don't put secrets there: the page gets its data from the function, which has guards.
