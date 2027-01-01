# Get started

You need JDK 25.0.3 or later, and Git. There are no releases yet, so you build Korvai from source.

## Install

```console skip
$ git clone https://github.com/CajunSystems/korvai.git
$ cd korvai
$ ./gradlew installDist
$ export PATH="$PWD/build/install/korvai/bin:$PATH"
```

The last line lets you type `korvai` in this terminal. Add it to your shell's profile, with the full path, to keep it.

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

`/ {Console}` is the function's row: the effects it may perform. A function that writes its result type but no row is pure. `main` writes neither, so both are inferred.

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
   = fix: add Console to the row of 'greet', or handle it here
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
