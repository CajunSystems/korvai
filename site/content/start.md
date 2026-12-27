# Get started

You need JDK 25 or later, and Git. There are no releases yet, so you build Weft from source.

## Install

```console skip
$ git clone https://github.com/CajunSystems/weft.git
$ cd weft
$ ./gradlew installDist
$ export PATH="$PWD/build/install/weft/bin:$PATH"
```

The last line lets you type `weft` in this terminal. Add it to your shell's profile, with the full path, to keep it.

## Run a program

Save this as `hello.weft`:

```weft run hello.weft
fun greet(name: String): Unit / {Console} =
  println("hello, " + name)

fun main() = greet("weft")
```

```console skip
$ weft run hello.weft
hello, weft
```

`/ {Console}` is the function's row: the effects it may perform. A function that writes its result type but no row is pure. `main` writes neither, so both are inferred.

## See an error

Take the row away, so that `greet` claims to be pure:

```weft error hello.weft
fun greet(name: String): Unit =
  println("hello, " + name)

fun main() = greet("weft")
```

```output
hello.weft:2:3: error: Console.println performs Console, but 'greet' must be pure
 2 |   println("hello, " + name)
   |   ^
   = fix: add Console to the row of 'greet', or handle it here
```

`weft check hello.weft` checks without running, and `weft check --json hello.weft` prints the same errors for tools.

## Test it

`test` blocks live next to the code. This one handles `Console` itself, to see what was printed:

```weft test hello.weft
fun greet(name: String): Unit / {Console} =
  println("hello, " + name)

test "greets by name" {
  var printed = ""
  handle greet("ada") with Console {
    println(line) -> { printed = printed + line; resume(()) }
    readLine() -> resume("")
  }
  assert(printed == "hello, ada", printed)
}
```

```output
ok    greets by name
1 passed, 0 failed
```

## Ship it

```console skip
$ weft build hello.weft
built hello.jar
$ java -jar hello.jar
hello, weft
```

With GraalVM 25 or later in `GRAALVM_HOME`, `weft build --native hello.weft` makes an executable that needs no Java. [The compiler](compiler.md#native-executables) says when that is the better choice.

## Next

- [Language tour](tour.md): the whole language on one page
- [Testing concurrency](testing.md): find a race with a seed
- [Clusters](cluster.md): run a program on several nodes
