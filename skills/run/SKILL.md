---
name: run
description: Writing cj recipes. The file format, :cj/args, how layers resolve, and moving a recipe between layers.
---

# Writing recipes

A recipe is one Clojure file, `recipes/NAME.clj`, in a layer root. `NAME` is
what `cj run NAME` uses. The first form is an `ns` with a docstring; its first
line is the description `cj run` lists. cj reads that form without evaluating
it.

```clojure
;; .cj/recipes/open-prs.clj
(ns open-prs
  "Open PRs in this repository as number and title.

  Reads with gh; changes nothing."
  {:cj/args [{:name :limit :type :int :default 30 :doc "Most PRs to list"}
             {:name :author :type :string :doc "Only PRs by this login"}]
   :cj/examples ["cj run open-prs" "cj run open-prs --limit 5"]}
  (:require [clajent.gh :as gh]))

(defn -main [{:keys [limit author]}]
  (cond->> (gh/pr-list {:cwd (System/getProperty "user.dir") :limit limit
                        :fields ["number" "title" "author"]})
    author (filter #(= author (get-in % ["author" "login"])))
    true (mapv #(select-keys % ["number" "title"]))))
```

`-main` returns data; cj prints it as EDN, and nil prints nothing. Throw
`ex-info` with a message and a `:kind` to fail with exit status 1. The working
directory is the directory `cj` was run from.

## Arguments

`:cj/args` in the ns attribute map is a vector of argument maps, so positional
order is explicit:

| Key | Meaning |
|---|---|
| `:name` | Keyword; the key in the options map and the flag name (`--name`) |
| `:type` | `:string` (default), `:int`, `:keyword`, or `:boolean` |
| `:positional` | Filled from bare arguments, in vector order |
| `:required` | Fail when not given |
| `:default` | Value when not given |
| `:doc` | One line for the argument table |

`:boolean` arguments are flags (`--dry-run`). Others take a value
(`--repo owner/name` or `--repo=owner/name`); positional arguments may also be
given by flag. cj parses and checks arguments before loading the recipe, so a
bad call fails fast without loading its dependencies. Unknown flags, missing
required arguments, extra positionals and values that do not parse fail with
`:kind :invalid-input` naming the argument. `-main` is called with one keyword
map, defaults applied.

Without `:cj/args`, cj calls `(apply -main args)` with the raw strings.

`:cj/examples` is a vector of command lines. `cj doc NAME` and
`cj run NAME --help` print the docstring, a usage line, the argument table and
the examples.

## Layers

| Layer | Recipes directory |
|---|---|
| built-in | `recipes/` in the clajent installation |
| user | `~/.config/cj/recipes/` (or `$XDG_CONFIG_HOME/cj/recipes/`) |
| project | `.cj/recipes/` in the current directory |

Project beats user beats built-in for the same name. `cj run --all` lists every
layer's recipes with paths and what shadows them.

A recipe usually starts in a project's `.cj/recipes/`. When it is useful across
repositories, copy the file to `~/.config/cj/recipes/`; nothing in it should
depend on the project beyond the working directory. When it belongs with
clajent, move it to `recipes/` in the clajent repository and add a test.
Delete the lower copy once the higher one is in place, or `cj run --all` shows
both.

## Checklist

- The docstring's first line says what it does and whether it changes anything.
- Pass an absolute `:cwd` to every library call.
- Return plain data; keep GitHub's string keys as they come.
- Use `cj doc clajent.NS` to find library functions; `cj skills examples` has
  common patterns.
