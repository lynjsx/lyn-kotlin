# Files, mail, cache

```kotlin
// app/AppSetup.kt
package app

import dev.lyn.http.LynApp
import dev.lyn.mail.LynMail
import dev.lyn.storage.LynStorage
import dev.lyn.kotlin.Env

fun configure(app: LynApp) {
    LynStorage.register("pictures", LynStorage.LocalDisk(app.project().config().root.resolve("storage/pictures"), "/pictures"))
    // Writes mails to the terminal. For real ones: LynMail.SmtpDriver("smtp.example.com", 587, "example.com").startTls().auth("shop", Env.get("SMTP_PASSWORD"))
    LynMail.use(LynMail.LogDriver())
}
```

```kotlin
// ui/api/pictures.lynk
@Route("/api/pictures", methods = ["POST"])
@Public
@RateLimit(20)
fun upload(picture: UploadedFile?): LynResponse {
    if (picture == null) fail(422, "Choose a picture.")
    picture.validate(2_000_000, "image/png", "image/jpeg")
    val name = picture.safeName()
    LynStorage.disk("pictures").put(name, picture.bytes)
    LynMail.deliver("owner@example.com", "A new picture", "<p>$name</p>", name)
    return LynResponse.json(mapOf("name" to name, "link" to LynStorage.signedUrl("pictures", name, 900)), 201)
}

@Route("/api/answer")
@Public
fun answer(): Map<String, Any?> = mapOf("value" to LynCache.remember("answer", 60) { slowAnswer() })

@Route("/api/answer", methods = ["DELETE"])
@Public
fun forgetAnswer(): Map<String, Any?> { LynCache.forget("answer"); return mapOf("ok" to true) }

private fun slowAnswer(): Any = System.nanoTime()
```

- `validate(most, kinds...)` looks at what the file really is, not at its name. `safeName()` is a random name with the
  right ending. Never use the name that the visitor's computer gave.
- `signedUrl()` is a link that works for so many seconds, for everybody who has it.
- Mail is sent while the request waits. Send it in a [job](queue-and-schedule.md) when that is too slow.
- Without `LynMail.use()` nothing is sent: mails are kept in memory, where Studio shows them.
- `LynCache.remember(key, seconds) { ... }` runs the block only when nothing is kept. The cache is this process's memory;
  `LynCache.use(...)` takes a folder or Redis instead.

S3, R2 and MinIO (`LynStorage.S3Disk`) and Redis come from Lyn Java and have not been tried with Lyn Kotlin.
