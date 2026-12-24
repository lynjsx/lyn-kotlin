# Editors

`lynk lsp` is a language server. It speaks the Language Server Protocol over its input and output, and works with every
editor that does. It has

- errors while you type, the ones of `lynk check`, in the files that aren't open too,
- completion: tags, props, attributes, annotations, names, and what a value has behind a dot,
- types on hover, and going to a definition, also in `app/`,
- the outline of a file.

Kotlin's compiler checks the whole project each time, which takes about a second for a small app. While a line isn't finished,
types come from the last state that compiled.

For Neovim 0.11 or newer:

```lua
vim.filetype.add({ extension = { lynk = 'lynk', lkot = 'lynk' } })
vim.lsp.config('lynk', { cmd = { 'lynk', 'lsp' }, filetypes = { 'lynk' }, root_markers = { 'lyn.json' } })
vim.lsp.enable('lynk')
```

There is no VS Code extension for `.lynk` files yet, and no formatter.
