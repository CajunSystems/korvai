# Projects

How `korvai.toml` works, and why it is as it is. [The command line](https://cajunsystems.github.io/korvai/cli/#projects) shows how to use it. It is a part of the [roadmap](https://github.com/CajunSystems/korvai/blob/main/docs/roadmap.md#next-projects).

```
orders/
  korvai.toml
  src/main.krv              what korvai run starts
  src/report/totals.krv     import report.totals.{total}
  examples/monthly.krv      import orders.report.totals.{total}
```

## What was decided

- **TOML,** as people, editors and agents know it, and it can have comments. `Toml.kt` reads the part that a manifest needs: no numbers, dates or texts over several lines.
  Whatever it takes means the same to every other reader of TOML, and all else is an error.
- **The name of a library is its own.** `csv` in `[libraries]` has to be a project that calls itself `csv`. So a name means the same in every file of a program, also in errors, in
  the classes of a jar, and for values that go to other nodes.
- **One library for each name.** Two versions of one in a program would have two types `Row` that do not fit together. If two libraries need different ones, nothing guesses: it is an error, and
  the project itself says which one to use. What the project names always wins.
- **Only what a manifest names can be imported.** A library that another one needs is there, but to import from it the project has to name it. Otherwise it would break when that other one
  does without it.
- **`src/csv.krv` is the front of the library `csv`,** as `import csv.{parse}` reads better than `import csv.csv.{parse}`.
- **A name of a file that is also one of a library is an error,** and not decided by an order that one has to know.
- **All tests of all files,** each file as a program of its own. A file that is part of a program may have effects that `deny` rules out, as long as the program handles them.
- **Names that are not known are errors,** in all of the manifest.

## Why there is no lock file

Others need one as a manifest says "1.2 or later", and something has to remember what that was. Here a library from git will be pinned by its commit, in the manifest itself. A commit is a hash of all
that is in it, also of the `korvai.toml` of that library, which pins what it needs in turn. So one file settles everything. A library in a folder is not pinned: it is there to be changed
together with the project.

## What a library can do

Its functions say so in their rows, and it cannot hide it: one that reads a file without `Files` in its row does not compile, also if it does so in `Runtime.live`. So nobody has to read its source to know whether
it uses the network. `add` and `update` are to show it, and what changed.

## Steps

| | Step | State |
| --- | --- | --- |
| 1 | The manifest, with libraries in folders and jars in files, and commands that need no file | Done |
| 2 | Libraries from git, pinned by their commit, and `korvai add` and `update`, which show their effects | |
| 3 | Jars from Maven, pinned by hash | |
| 4 | A version policy for the language and the JDK, a guide, and an example project | |

Not planned for now: a registry, working out what a jar needs from Maven, and functions that are only for a library itself but for all of its files.
