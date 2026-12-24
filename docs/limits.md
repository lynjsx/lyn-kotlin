# Limits

What is missing or different in 0.1.0.

## In the browser part

- Only what [the list](browser-stdlib.md) has works in handlers and in markup that follows state. Anything else is a
  compile error. Compute it on the server: in a `val` that isn't built from state, or in an `@Rpc` function.
- `Float`, `Long` beyond 2^53 in calculations, dates, `Regex`, `StringBuilder`, `buildString`, `buildList`, sequences with `yield`, coroutines and
  classes of your own that aren't `data class` or `enum class` aren't there.
- `call()` asks this site or others by HTTP; its answers are texts, numbers, lists, maps and data classes. A Promise of a
  script of your own can't be waited for.
- A function inside a `@Shared` function isn't there: put it at the top of the file, with `@Shared` too.
- A `@Shared` function and a component's body can't start a server call: only handlers can.

## Elsewhere

- Components aren't generic, and a component can't be a member of a class.
- The names of components are unique in a project.
- A migration in Kotlin is compiled with the app, so a mistake in one stops the app.
- There is no Spring or servlet adapter, no VS Code extension, no formatter and no Gradle or Maven plugin. A library goes
  into the class path with `LYNK_CLASSPATH`.
- Windows hasn't been tried.
- Kotlin 2.5.0 is built in. Another version can't be chosen.
