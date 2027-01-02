# Projects

How `korvai.toml` works, and why it is as it is. [Your first project](https://cajunsystems.github.io/korvai/project/) builds one step by step. [The command line](https://cajunsystems.github.io/korvai/cli/#projects) shows how to use it. 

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

Others need one as a manifest says "1.2 or later", and something has to remember what that was. Here a library from git is pinned by its commit, in the manifest itself. A commit is a hash of all
that is in it, also of the `korvai.toml` of that library, which pins what it needs in turn. So one file settles everything. A library in a folder is not pinned: it is there to be changed
together with the project.

## What a library can do

Its functions say so in their rows, and it cannot hide it: one that reads a file without `Files` in its row does not compile, also if it does so in `Runtime.live`. So nobody has to read its source to know whether
it uses the network. `korvai add` shows it, and `korvai update` what changed.

## Libraries from git

- **The name is not on the command line,** as a library has only its own: `korvai add <repository>` reads it from there.
- **The commit decides.** The version next to it is for people and for `update`. If a tag is another commit by now, `update` says so and stays with the one that is pinned.
- **`version = "HEAD"`** is what a library gets whose repository has no versions, and `update` follows that. An entry with only a commit says that somebody wanted this one, so `update` leaves it alone.
- **An update that breaks a project is taken back,** with the errors that `korvai check` gives then. `add` is not, as it may be what solves them, or somebody wants to change the program
  for it.
- **A commit is a folder** in `~/.korvai/libraries`, with its name, and without the history. It gets there in one step, when it is complete, so several commands can need it at the same time. All projects share it.
  Nobody looks at it again, so do not edit it there.
- **Downloading runs nothing:** no hooks and no filters, also not those that somebody has for all repositories, no submodules, and no links, which could lead out of the folder. A library from git cannot name folders
  or jars outside of its repository.
- **Git itself gets it,** so private repositories work as they do for its user. It is never allowed to ask for a password, as a tool may be waiting for it. An address with a password in it is an error, as others read the
  manifest.
- **`add` works when the project does not,** as two versions of a library are solved with it.
- **Only the line of the library changes** in a manifest. Comments and all else stay as people wrote them.
- **A built program is the same wherever it is built:** in what it says about errors, files are called `src/main.krv` and `csv-3f2a9c4/src/csv.krv`, and not after the folder of somebody's home.

## Jars from Maven

- **The hash decides.** `maven` says where a jar is from, and `sha256` which one it is. If the repository has another one under that name by now, it is not taken. The one on this
  disk is checked each time, and downloaded again if it broke.
- **Nothing works out what a jar needs.** `korvai add` reads its description, and says what is missing, with the command that adds it. So the manifest has all jars of a program, and nobody has to ask which version
  won. Often a program needs less: an annotation for a compiler, or a way to write logs that is not used.
- **A version cannot be told from every description,** as some are in yet another file. Then it is left out, and `korvai add` takes the newest.
- **A jar has the name of its artifact,** and somebody can choose another. Two entries for the same one are an error. If libraries have different names for it, it is still one jar.
- **Two versions of a jar are an error,** as with libraries, until the project itself says which one to use.
- **The newest version** is the highest without letters such as `-beta` in it. Some projects have two kinds, such as `-jre` and `-android`, and an entry stays with its own.
- **Another repository** is for a machine and not for a project, as the hash says what a jar is: `KORVAI_MAVEN` has its address, or several. The first that has a
  jar says which version is the newest: with the newest of all, whoever can write to one of them could replace a jar of another.

## Steps

| | Step | State |
| --- | --- | --- |
| 1 | The manifest, with libraries in folders and jars in files, and commands that need no file | Done |
| 2 | Libraries from git, pinned by their commit, and `korvai add` and `update`, which show their effects | Done |
| 3 | Jars from Maven, pinned by hash, and `korvai add` and `update` for them | Done |
| 4 | [A version policy](versions.md) for the language and the JDK, `korvai new`, [a guide](https://cajunsystems.github.io/korvai/project/), and [an example project](https://github.com/CajunSystems/korvai/tree/main/examples/teashop) | Done |

Not planned for now: a registry, taking what a jar needs without asking, and functions that are only for a library itself but for all of its files.
