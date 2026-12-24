# Endpoints

A function with `@Route` answers at an address. What it returns becomes JSON: data classes, lists, maps, numbers, texts.

```kotlin
// ui/api/items.lynk
data class Item(val id: Int, val name: String, val price: Double)

private val items = java.util.concurrent.ConcurrentHashMap(mapOf(1 to Item(1, "Tea", 4.5)))

@Route("/api/items")
@Public
fun listItems(search: String = ""): List<Item> = items.values.filter { search in it.name }.sortedBy { it.id }

@Route("/api/items/{id}")
@Public
fun showItem(id: Int): Item = items[id] ?: fail(404, "There is no item $id.")

@Route("/api/items", methods = ["POST"])
@Public
@RateLimit(60)
fun addItem(req: LynRequest): LynResponse {
    val data = validate(req.jsonMap(), mapOf("name" to "required|string|min:2|max:80", "price" to "required|numeric|min:0"))
    val item = Item(items.size + 1, data["name"].toString(), (data["price"] as Number).toDouble())
    items[item.id] = item
    return LynResponse.json(item, 201)
}

@Route("/api/items.csv")
@Public
fun itemsAsCsv(): LynResponse {
    val res = LynResponse.text(items.values.joinToString("\n") { "${it.id},${it.price}" }, 200)
    res.headers["Content-Type"] = "text/csv; charset=utf-8"
    return res
}
```

- Every endpoint and every `@Rpc` function says who may use it: `@Public`, `@Auth` or `@Permission`. Without one it is a
  compile error.
- Parameters come from the address, the query, a form or a JSON body, by their names. A value of another type is a 400
  that names the parameter. A parameter with a default may be missing.
- A parameter of the type `LynRequest` is the request: `req.header("accept")`, `req.query("page")`, `req.jsonMap()`,
  `req.file("picture")`.
- A method that an address doesn't have is a 405.

`fail(status, message)` refuses. Any other exception is a 500: its message goes to the log, and to the page only while
you develop on your own computer.

## Checking input

`validate(data, rules)` returns only what has a rule. A rule is a list with `|` between:
`required`, `nullable`, `string`, `int`, `integer`, `numeric`, `email`, `url`, `min:N`, `max:N`, `in:a,b,c`. `min` and
`max` are lengths for texts and values for numbers.

Its refusal is a 422 with the problems by field: `{"errors": {"name": ["..."]}}`. In a handler `fieldErrors(e)` has them.
