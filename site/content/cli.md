# Command line

```text
{{usage}}
```

## Exit codes

| Code | Meaning |
| --- | --- |
| 0 | All is well |
| 1 | The program was rejected, failed or panicked, or a test failed |
| 2 | The command could not be understood, or there is no such file, project or name |

A program that ends with [`exit(message, code)`](tour.md#arguments-and-environment-variables) has its own code.

## Projects

A folder with a `korvai.toml` is a project. `korvai new orders` makes one, and [Your first project](project.md) builds one step by step. In it, and in all folders below, no command needs a file:

```toml
[project]
name = "orders"
korvai = "0.6"                       # the version that it is written for

[libraries]
csv = { folder = "../csv" }          # another project, by its name
text = { git = "https://github.com/ann/text", version = "v1.2.0", commit = "3f2a9c41d0..." }

[java]
postgresql = { maven = "org.postgresql:postgresql:42.7.4", sha256 = "188976721e..." }
ours = { file = "lib/ours.jar" }      # a jar that is in the project

[build]
deny = ["Java"]
```

| Command | What it does in a project |
| --- | --- |
| `korvai run` | Runs `src/main.krv`. Arguments for the program come after `--` |
| `korvai test` | Runs the tests of all files in `src`, and says which file each is from |
| `korvai check` | Checks all files in `src`, and lists the errors of all of them |
| `korvai build` | Makes a jar in the folder of the project, with its name |
| `korvai why Http` | Asks about `src/main.krv` |
| `korvai show csv` | Shows what a module of a library has, or [whatever has that name](#looking-up-a-name) |
| `korvai fmt` | Lays out all files in `src` |
| `korvai new <folder>` | Makes a new one there, with a program and a test, or with `--library` for others to use. The folder has to be empty |
| `korvai add` and `korvai update` | [Libraries from git](#libraries-from-git) and [jars from Maven](#jars-from-maven) |

Each still takes a file, and then does as it always did, with the libraries of the project that the file is in.

- **Imports** start in `src`. Those of a library start with its name: `import csv.write.{row}` is from its `src/write.krv`, and `import csv.{parse}` from its `src/csv.krv`.
- **Files outside of `src`,** such as examples, import what is next to them, and the project itself by its name.
- **What a library needs** comes along: the libraries and jars that its own `korvai.toml` names. To import from one of these, name it in yours too.
- **A name is one library** in all of a program. If two libraries need different ones of the same name, that is an error until your own `korvai.toml` says which to use. The same goes for jars.
- **A jar** can need others itself, which have to be there too. `korvai add` says which. `--class-path` adds to those of the manifest.
- **`deny`** rules out effects, as [`--deny`](#denying-effects) does, for every program in `src`. If there is no `src/main.krv`, the project is a library, and it goes for all files.
- **A file belongs to the project that it is in,** also if you name it: `korvai run examples/demo.krv` has the libraries and the `deny` of the nearest `korvai.toml` above it. So a mistake in that one is an error there too.
- **`korvai`** is the version that it is written for. An older one does not take it. A newer one does, and if there are errors, it says [what changed](versions.md) since then.
- **Only what is listed here** can be in a `korvai.toml`. A name that is not known is an error, so a misspelt one is noticed.

[How it works, and why](projects.md) has more.

### Libraries from git

`korvai add` finds the newest version of a library, writes it into the `korvai.toml`, and shows what each of its modules does:

```console skip
$ korvai add https://github.com/ann/korvai-csv
korvai: getting v1.2.0 from https://github.com/ann/korvai-csv
added csv v1.2.0
  csv: pure
  csv.load: Fail, Files
```

`korvai update` takes the newest versions, of all libraries or of those that it names, and shows what is different:

```console skip
$ korvai update csv
korvai: getting csv v1.3.0 from https://github.com/ann/korvai-csv
csv v1.2.0 -> v1.3.0
  csv: pure -> Http
```

- **The effects** are those in the rows of its public functions, and in those of the functions that they give back. What a library does is always in its rows, so `csv` cannot use the network without you seeing it here.
- **The commit decides,** and the version is for people. If somebody moves the tag, you still get the same.
- **Versions** are tags such as `v1.2.0` or `1.2`. Others, such as `v2.0.0-beta`, are only taken if you ask: `korvai add --version v2.0.0-beta <repository>`, which also takes any other tag or a whole commit. This is also how to go back to an older one.
- **Without such tags** you get the newest commit, with `version = "HEAD"`, and `update` takes the newest one then.
- **A commit that you ask for** has no version in the manifest, and `update` leaves it alone.
- **An update that breaks your project** shows the errors of `korvai check`, and leaves the `korvai.toml` as it was. To take it and change your files for it, add that version.
- **What is missing is downloaded** by the command that needs it, once, to `libraries` in `~/.korvai`. After that no network is needed. Nothing of a library is run when it is downloaded.
- **It needs `git`,** and uses the keys and passwords that git knows. It never asks for any. An address is `https://`, `ssh://`, `file://` or `git@host:path`.
- **A library in a folder** can be added too: `korvai add ../csv`.

### Jars from Maven

`korvai add` takes them by their group and artifact, and says what they need:

```console skip
$ korvai add com.zaxxer:HikariCP org.postgresql:postgresql:42.7.4
korvai: getting HikariCP 7.1.0 from https://repo1.maven.org/maven2
added HikariCP 7.1.0
korvai: getting postgresql 42.7.4 from https://repo1.maven.org/maven2
added postgresql 42.7.4
they say that they need more, which is not here; to add that:
  korvai add org.slf4j:slf4j-api:2.0.17 org.checkerframework:checker-qual:3.42.0
```

- **The hash decides.** `sha256` says which jar it is, so everybody gets the same one, or an error. Do not write it yourself: `korvai add` does.
- **What a jar needs** is for you to decide. A program often does without some of it.
- **Without a version** you get the newest one, but none such as `2.0-beta`. For these, name it. This is also how to go back to an older one.
- **`korvai update`** takes the newest versions of jars too, and says if the first number of one is another.
- **They are downloaded once,** to `jars` in `~/.korvai`. `korvai build` puts copies next to the program.
- **Another repository** than Maven Central is used if its address is in `KORVAI_MAVEN`, such as a mirror in a company. It can have several, with spaces between them. Maven Central is then only used if it is one of them:

```bash
export KORVAI_MAVEN="https://repo1.maven.org/maven2 https://jitpack.io"
```

- **Their order counts.** `korvai add` takes the newest version that the first one with such a jar has, even if a later one has a newer. So a later one cannot slip you a newer jar under a name that is in an earlier one. A version that you name comes from the first that has it. `korvai update` stays with a repository that has your version.
- **A jar that is in the `korvai.toml`** can come from any of them, as its hash says which one it is.

## Arguments of a program

`korvai run` takes its own options before the file. In a [project](#projects) without a file, `--` is in its place. All that comes after it is for the program, which gets it from [`args()`](tour.md#arguments-and-environment-variables):

```console skip
$ korvai run --node ann chat.krv --color never
$ java -jar chat.jar --node ann --color never
$ java -jar chat.jar --node ann -- --node "is for the program"
```

- A jar or an executable takes the options for clusters first. What comes after the first that is none of these, or after `--`, is for the program.
- A program that never calls `args` takes no arguments. Giving it some is an error, with exit code 1.
- A library for Java has no arguments, so `args()` is empty there. `env` works as everywhere.

## Errors as JSON

`korvai check --json <file>` prints a list to standard output, which is empty when there are no errors:

```console skip
$ korvai check --json load.krv
[{"file": "load.krv", "line": 3, "column": 36, "message": "query performs Fail[String], but 'load' allows only {Clock}", "fix": "add Fail[String] to the row of 'load', write / _, or handle it here"}]
```

| Field | Type | Meaning |
| --- | --- | --- |
| `file` | string | The file with the error, which may be an imported one |
| `line`, `column` | number | Where it is, counting from 1 |
| `message` | string | What is wrong |
| `fix` | string or null | What to do about it, if that is known |

With [`--warn`](#errors-that-nobody-sees) each also has a `severity`, which is `"error"` or `"warning"`.

A syntax error is reported alone, because nothing after it can be trusted. Errors in names, and then in types and effects, are reported all at once.

## Errors that nobody sees

`korvai check --warn <file>` also lists where the program goes on after any error without a look at it:

```console
$ korvai check --warn examples/leader.krv
examples/leader.krv:28:75: warning: this drops every error unseen
 28 |     Found(l) -> recover({ Some(ask(l, { r -> WhoLeads(r) }, 1.second)) }) { _ -> None }
    |                                                                           ^
```

- This can be right, as it is here: whoever does not answer is not the leader. So it is no error, and the exit code stays 0. It is a list to go through in a review.
- It also lists a function with `/ _` for its row that is pure, where no row says more.
- It finds `{ _ -> ... }` after `recover`, also as the last of several cases, and `with _ -> ...`. A case with a type, such as `_: FileError -> ...`, says what it drops and is not listed.
- It looks at the file and what it imports, tests included, but not at libraries.
- If the program has errors, it lists only these.

## Looking up a name

`korvai show <name>` prints what has that name, as it is declared and with its comment, in Korvai's library, in the project and in its libraries:

```console
$ korvai show createFolder
fun createFolder(path: String): Unit / {Files, Fail[FileError]}   // also those above it
$ korvai show map
fun Option.map[A, B, e](o: Option[A], f: (A) -> B / e): Option[B] / e
fun List.map[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e
```

For a module it prints all that is `pub`. In [`examples/teashop/shop`](https://github.com/CajunSystems/korvai/tree/main/examples/teashop/shop), which has a library `money`:

```console skip
$ korvai show money
// Amounts of money. They are counted in cents, as a Double has no exact 0.1.
value Money(cents: Int)
fun plus(a: Money, b: Money): Money
fun times(a: Money, count: Int): Money
fun shown(a: Money): String
$ korvai show plus
import money.{plus}
fun plus(a: Money, b: Money): Money
```

- **A name** can be a function, a type, an effect, or a part of one: `List.map` is one of several, `List` is the type with all its methods, `nextInt` shows its effect, and `money.plus` is the one of that module.
- **What needs an import** comes with it.
- **Nothing is downloaded,** and the project need not compile. A library that is not there yet is named on the error stream; `korvai check` gets it.
- If nothing has the name, the exit code is 2.

## Formatting

`korvai fmt <file>...` puts files in the standard layout and prints the names of those that it changed. With `--check` it changes nothing, prints the names of those that it would change, and exits with code 1 if there are any, which is meant for CI.

- Where lines break is up to you: it never joins or splits them. It sets the indentation, the spaces in a line, blank lines, and the column of comments at the end of lines.
- The only things that it adds are parentheses around what an `if` or `match` decides on, if that has a function in braces: `match (xs.find { x -> x > 1 }) {`.
- The arrows of cases on lines that follow each other are put in one column if you have moved one of them with more than one space.
- It changes nothing in strings, `${ }` included, and nothing in a file with a syntax error.
- A file that is not in UTF-8 or cannot be written stays as it was. The others are still formatted, and the exit code is 1.
- A changed file is replaced, not written over, so its folder has to be writable. A hard link to it keeps the old text, and the file belongs to whoever ran the command.

## Guide for AI agents

`korvai agents` puts the [guide for AI agents](agents.md) into the project in the current folder, and prints the names of the files that it made or changed:

| File | Read by | What it gets |
| --- | --- | --- |
| `AGENTS.md` | Codex, opencode, pi and others | The guide that belongs to this `korvai` |
| `CLAUDE.md` | Claude Code | The line `@AGENTS.md`, which includes it |

- It writes between two comments, `korvai agents: begin` and `korvai agents: end`, and changes nothing outside of them. Write your own rules above or below these two: what is between them is replaced the next time.
- Run it again after an update of `korvai`. `korvai agents --check` changes nothing, prints the names of the files that it would change, and exits with code 1 if there are any.
- It changes neither file if one is not in UTF-8, has only one of the two comments, or has a copy of the guide that was pasted in. The exit code is then 1.
- A `CLAUDE.md` that has the line already, or is a link to `AGENTS.md`, stays as it is.
- `korvai agents --print` prints the guide and writes no file.

## Java libraries

[Files, HTTP and databases](calling-java.md) shows a program with a database driver.

`--class-path` names the jars whose classes a program [declares](java.md), with all that they need themselves. Every command that reads the program needs it, unless the `korvai.toml` of a [project](#projects) names them:

```console skip
$ korvai run --class-path 'lib/*' orders.krv
$ korvai build --class-path 'lib/*' orders.krv
built orders.jar and orders-libs, which it needs next to it
$ java -jar orders.jar
```

- Functions of a library have the effect `Blocking`, not `Java`.
- Several jars are separated by `:`, or by `;` on Windows. `lib/*` means all jars in the folder `lib`; put it in quotes, so that the shell leaves it alone. The option can be given several times.
- `korvai build` copies the jars to a folder next to the program's own, and `--native` puts them into the executable.
- The exit code is 2 if one of them is not there or not a jar.

## Libraries for Java

`korvai build --library` makes a jar that Java programs [call](java.md#korvai-from-java). The file needs no `main`.

- It lists the methods that Java gets, and on the error stream the `pub` functions that it leaves out, with the reason. If none is left, the exit code is 1.
- `--package com.example.shop` names the package of the classes. Without it, the package is called after the file.
- `--native` cannot be given as well.

## Denying effects

`korvai check --deny <Effect> <file>` also rejects a program that has that effect where nothing in the program handles it. Give `--deny` several times for several effects.

```console
$ korvai check --deny Clock examples/counter.krv
examples/counter.krv:32:22: error: app performs Clock, which is denied
 32 |   Runtime.live.run { app() }
    |                      ^
    = fix: handle Clock here, or do without it
examples/counter.krv:35:21: error: Actors.spawn performs Clock, which is denied
 35 |   val c = findChild(spawn("sup") { supervisor() }, counterKey, 1.second)
    |                     ^
    = fix: handle Clock here, or do without it
```

- It looks at `main`, the tests of the file and each `entry` that other nodes can start, along with all that they call, in imported modules too.
- A file without `main` is there for others to call, so none of its functions may have the effect.
- An effect that the program handles itself is allowed, such as a `Clock` that stands still.
- `Runtime.live.run` gives its body the real clock and the like without a trace in the row around it, so what its body performs is looked at wherever it is called.
- What counts is the row: a `main` that declares an effect without performing it is rejected as well.
- If there is no effect of that name, the exit code is 2, so that a misspelt name is noticed.

## Where an effect comes from

`korvai why <Effect> <file>` shows the calls through which the program performs an effect, down to the operation. An error names only the nearest function.

```console
$ korvai why Clock examples/leader.krv
'candidate' performs Clock:
  examples/leader.krv:15:11: 'candidate' calls Clock.sleep

'lead' performs Clock:
  examples/leader.krv:22:20: 'lead' calls candidate
  examples/leader.krv:15:11: 'candidate' calls Clock.sleep
```

- It starts from the same places as `--deny`, and shows one of the shortest ways for each. `korvai why --in <function> <Effect> <file>` starts from one function of the file instead.
- It follows functions that are passed on or kept in a value. Where that is not possible, the last line says that the call performs the effect by its type.
- It also answers for a program with errors in its types or effects, and says that there are some.
- The exit code is 0 whatever the answer is, 1 if the file cannot be read as a program, and 2 if there is no such effect or function.

`korvai why <var> <file>` does the same for a `var` that [cannot be shared](compiler.md#who-can-use-a-var). The error names the place where a function that uses it is passed on, and this shows the whole way, through parameters and other functions. For this file:

```korvai error shared.krv
fun background[e](f: () -> Unit / e): Unit / {Fiber | e} = {
  fork { f() }
  ()
}

fun main() = scope {
  var n = 0
  background { n = n + 1 }
}
```

```output
shared.krv:8:14: error: var 'n' cannot be shared with another fiber or actor, and a function that uses it gets there from here
 8 |   background { n = n + 1 }
   |              ^
   = fix: copy it to a val first, or keep it in an actor or a handler
```

```console
$ korvai why n shared.krv
var 'n' at shared.krv:7:7 reaches another fiber or actor:
  shared.krv:8:16: a function uses 'n'
  shared.krv:8:14: 'main' passes it to 'background'
  shared.krv:2:8: 'background' passes 'f' to Fiber.fork, which hands it to another fiber or actor
```

- It answers for each `var` of that name in the program, also when none is shared.
- Other errors have to be fixed first, but for those about `Mutation`. One of them can be a `var` that the body of a `fork` or `spawn` uses itself: that error already says all there is.

## Environment

| Variable | Meaning |
| --- | --- |
| `KORVAI_SECRET` | The secret that the nodes of a cluster share, at least 32 characters |
| `KORVAI_HOME` | Used in place of `~/.korvai`, where libraries from git, jars from Maven and the secret of clusters are |
| `KORVAI_MAVEN` | The addresses of one or more Maven repositories, with spaces between them, used in place of Maven Central |
| `JAVA_HOME` | Where JDK 25 or later is. A native `korvai` looks up classes in it, for [programs that call Java](java.md#running-and-building) |
| `GRAALVM_HOME` | Where GraalVM for JDK 25.0.3 or later is, for `korvai build --native` |

[Clusters](cluster.md) explains the cluster options.
