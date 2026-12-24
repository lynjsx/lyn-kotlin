# Pages

A file in `ui/pages` is a page. Its place is its address:

| File | Address |
| --- | --- |
| `index.lynk` | `/` |
| `about.lynk` | `/about` |
| `products/index.lynk` | `/products` |
| `products/[sku].lynk` | `/products/mug`: the parameter `sku` |
| `docs/[...path].lynk` | `/docs/a/b/c`: the parameter `path` is `a/b/c` |
| `layout.lynk` | None: it is around the pages of its folder and the folders below |
| `not_found.lynk` | None: it is shown for addresses that don't exist |

The component with `@Page("/some/{id}")` says its address itself, wherever its file is.

```kotlin
// ui/pages/layout.lynk
fun Layout(children: LynNode): LynNode {
    Page.title("Tea shop")
    Page.head("<link rel=\"stylesheet\" href=\"/site.css\">")
    return (
        <div>
            <nav><a href="/">Home</a> <a href="/products">Products</a></nav>
            <main>{children}</main>
        </div>
    )
}
```

```kotlin
// ui/pages/index.lynk
fun Home(): LynNode = <h1>Welcome</h1>
```

```kotlin
// ui/pages/products/index.lynk
data class Product(val sku: String, val name: String)

val products = listOf(Product("green-tea", "Green tea"), Product("mug", "Mug"))

fun Products(): LynNode {
    val q = Page.query("q").trim()
    val found = products.filter { it.name.contains(q, ignoreCase = true) }
    Page.title("Products")
    return (
        <section>
            <form><input name="q" value={q} aria-label="Search" /></form>
            <ul>{found.map { <li><a href="/products/${it.sku}">{it.name}</a></li> }}</ul>
        </section>
    )
}
```

```kotlin
// ui/pages/products/[sku].lynk
import ui.pages.products.products

fun ProductPage(sku: String): LynNode {
    if (sku == "tea") return Page.redirect("/products/green-tea")
    val product = products.firstOrNull { it.sku == sku } ?: fail(404, "There is no product $sku.")
    Page.title(product.name)
    return (<article><h1>{product.name}</h1></article>)
}
```

```kotlin
// ui/pages/not_found.lynk
fun NotFound(): LynNode = <p>Nothing here. <a href="/">Home</a></p>
```

## The page itself

`Page` has what belongs to the whole answer: `title(text)`, `head(html)`, `status(code)`, `header(name, value)`,
`redirect(path)`, `redirectExternal(url)`, `query(name)`, `param(name)`, `path()` and `request()`. The page's title wins
over the layout's.

`Page.redirect()` goes to this site only. `Page.redirectExternal()` says that another site is meant.

`Page.head()` puts HTML into the head as it is: never with something that a visitor wrote.

## Moving between pages

With `"navigation": "spa"` in `lyn.json` a click on a link loads only the page inside the layout; the layout keeps its
state. With `"mpa"` every page is loaded as a whole. `data-reload="true"` on a link asks for a whole page, as for a
download. In a handler it is `Browser.navigate("/products")`, and after signing in or out
`Browser.navigate("/", reload = true)`, as the layout changes too.
