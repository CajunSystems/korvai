# Get started

## Install

On Linux, or a Mac with an Apple chip:

```console skip
$ curl -fsSL https://cajunsystems.github.io/korvai/install.sh | sh
```

It puts Korvai into `~/.korvai`, changes no other file, and prints the line that lets you type `korvai` in every terminal. Run it again to update.

There are two kinds, and it takes the one that fits your machine:

| | For the JVM | Native |
| --- | --- | --- |
| You get it | with JDK 25.0.3 or later | without one |
| Programs run | compiled | on an interpreter, which is slower |
| Programs that call Java | run | do not run. To check and build them takes a JDK |
| It starts | in half a second | at once |

Both make the same jars. To choose, end the line with `sh -s -- --native` or `sh -s -- --jvm`. With `--version 0.5.0` after that, it takes that version.

**On Windows**, install [JDK 25](https://adoptium.net), unpack `korvai.zip` from the [latest release](https://github.com/CajunSystems/korvai/releases/latest), and add its `bin` folder to your `PATH`. That is also the way for a Mac with an Intel chip.

**To remove it**, delete `~/.korvai`. Libraries that it has fetched are in there too, and the secret of your clusters, if you have any.

## Run a program

Save this as `hello.krv`:

```korvai run hello.krv
fun greet(name: String): Unit / {Console} =
  println("hello, " + name)

fun main() = greet("korvai")
```

```console skip
$ korvai run hello.krv
hello, korvai
```

`/ {Console}` is the function's row: the effects it may perform. A function that writes its result type but no row is pure. `main` writes neither, so both are inferred. With `/ _` for the row, only that is inferred.

## See an error

Take the row away, so that `greet` claims to be pure:

```korvai error hello.krv
fun greet(name: String): Unit =
  println("hello, " + name)

fun main() = greet("korvai")
```

```output
hello.krv:2:3: error: Console.println performs Console, but 'greet' must be pure
 2 |   println("hello, " + name)
   |   ^
   = fix: add Console to the row of 'greet', write / _, or handle it here
```

`korvai check hello.krv` checks without running, and `korvai check --json hello.krv` prints the same errors for tools.

## Test it

`test` blocks live next to the code. This one handles `Console` itself, to see what was printed:

```korvai test hello.krv
fun greet(name: String): Unit / {Console} =
  println("hello, " + name)

test "greets by name" {
  var printed = ""
  handle greet("ada") with Console {
    println(line) -> { printed = printed + line; resume(()) }
    readLine() -> resume(None)
  }
  assert(printed == "hello, ada", printed)
}
```

```output
ok    greets by name
1 passed, 0 failed
```

## Start a project

A program of more than one file is a project. `korvai new` makes one that works:

```console skip
$ korvai new hello
made hello with korvai.toml and src/main.krv
to try it: cd hello, and then korvai run or korvai test
```

[Your first project](project.md) goes on from there.

## Ship it

```console skip
$ korvai build hello.krv
built hello.jar
$ java -jar hello.jar
hello, korvai
```

With GraalVM for JDK 25.0.3 or later in `GRAALVM_HOME`, `korvai build --native hello.krv` makes an executable that needs no Java. [The compiler](compiler.md#native-executables) says when that is the better choice.

## Next

- [Your first project](project.md): several files, a library and a database
- [Language tour](tour.md): the whole language on one page
- [Layering errors](errors.md): how errors get from the bottom of a program to its edge
- [Testing concurrency](testing.md): find a race with a seed
- [Clusters](cluster.md): run a program on several nodes
