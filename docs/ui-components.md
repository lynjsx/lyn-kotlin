# Ready-made components

```sh
lynk ui:list
lynk ui:add DataTable      # copies ui/components/DataTable.lynk into the app; --all for all of them
```

The copy is yours: change it as you like. Lyn doesn't touch it again.

```kotlin
// ui/pages/index.lynk
@Page("/")
fun Teas(): LynNode {
    val teas = (1..100).map { mapOf("id" to "$it", "name" to "Tea $it", "price" to "${it % 9 + 3}") }
    val headings = mapOf("name" to "Name", "price" to "Price")
    return (
        <main>
            <DataTable rows={teas} columns={headings} perPage={10} title="Teas" />
            <VirtualList rows={teas} columns={headings} height={300} />
            <CrudPanel title="Draft" columns={headings} required={listOf("name")} />
            <Pagination page={3} lastPage={12} total={117} perPage={10} baseUrl="/?page=" />
        </main>
    )
}
```

| | |
| --- | --- |
| `DataTable` | A table with a search, sorting, rows to pick and pages |
| `VirtualList` | A list of thousands of rows of which only the visible ones are in the page |
| `CrudPanel` | Adds, changes and deletes records in the browser. For prototypes: nothing is kept |
| `Pagination` | A bar of pages. Links only, no script |

## A page for a table

```sh
lynk ui:crud Book --fields=title:string,price:float,notes:text:nullable --auth
```

This writes `ui/pages/books.lynk`, which lists, searches, sorts, adds, changes and deletes the rows of the table `books`,
and a migration when there is no such table yet. The types are `string`, `text`, `email`, `int`, `float` and `bool`. For a
table that exists, leave `--fields` out. Columns that look like secrets or rights (`password`, `role`, `is_admin`) are
left out then, and a remark says so.

With `--auth` only signed-in visitors get in. Without it everybody can change the rows.

`lynk ui:export FILE` makes one `.lyn-ui.json` file of a component, and `lynk ui:install FILE` puts it into another app.
Read what others made before you install it: it is code that runs on your server.
