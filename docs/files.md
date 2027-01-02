# Files

How item 6 of [Everyday data](done.md#everyday-data) works, and why it is as it is. [The tour](https://cajunsystems.github.io/korvai/tour/#files) shows how to use it.

## What a program looks like

```korvai
fun main() = recover({
  val lines = readText("orders.csv").split("\n")
  writeText("report.txt", report(lines))
}) { e -> println(e.message) }

fun report(lines: List[String]): String = lines.map { l -> l.split(",").join(" ") }.join("\n")

test "writes a report" {
  withFilesInMemory(emptyMap().put("orders.csv", "tea,2".toBytes)) {
    main()
    assert(readText("report.txt") == "tea 2")
  }
}
```

No Java is declared, and the test touches no disk.

## Functions

All have `{Files, Fail[FileError]}` in their row, but for `syncFile`, which has `Sync` instead of `Files`.

| | |
| --- | --- |
| `readText(path): String`, `readBytes(path): Bytes` | The whole file. Bytes that are not UTF-8 are a failure of `readText`, not question marks |
| `writeText(path, text)`, `writeBytes(path, bytes)` | Makes the file, or replaces what is in it. Its folder has to be there: `Missing` means that one here |
| `appendText(path, text)` | Makes the file if it is not there, but not its folder |
| `listFolder(path): List[String]` | Names without the path, sorted |
| `fileInfo(path): Option[FileInfo]` | `None` if nothing is there. Otherwise its size, which is 0 for a folder, and whether it is one |
| `createFolder(path)` | Also those above it, which stay if a later one fails. Fine if it is there already |
| `deleteFile(path)` | A file or an empty folder. A failure if nothing is there |
| `moveFile(from, to)` | Replaces a file at `to`, but not a folder. The folder of `to` has to be there |
| `syncFile(path)` | Waits until a file is on the disk, and its name in its folder. For a folder, that is the names in it, and its own. Has `Sync` in its row, and not `Files` |
| `replaceText(path, text)` | Replaces what is in a file in one step that a [power cut](#power-cuts) cannot break. Also has `Sync` |

```korvai
record FileError(path: String, problem: FileProblem)
type FileProblem = Missing | NoAccess | NotText | WrongKind | NotEmpty | OtherProblem(message: String)
```

`e.message` says it for people, as in `no/log.txt: it is not there, or its folder is not`. `Missing` does not say which of the two it is, as only the operation knows whether the file has to be there.

`WrongKind` is a folder where a file is needed, or the other way round. There is no `readLines`: `readText(path).split("\n")` does it.

## Bytes

`Bytes` is a built-in type whose value never changes: `size`, `isEmpty`, `get(i)`, `take`, `drop`, `concat` and `toList`. `text.toBytes` and
`[1, 2].toBytes` make them, and `bytes.toText` is an `Option`. `take` and `drop` copy nothing, so a program can go through a file piece by
piece. It is compared by value, can be sent to another node, and is `byte[]` for Java, copied both ways.

## The effect

**Operations give a result, and functions turn it into a failure.** A failure inside a handler's clause
[ends the whole `handle`](semantics.md#handlers), wherever the operation was performed. If `readText` were an operation that fails, `recover`
around it would work with the default handler and not with one written in Korvai. So the operations of `Files` give
`FileOk(value)` or `FileFailed(error)`, and the functions above call `fail`, where the program can handle it. Only those who write a handler
see the results.

- **`main` and entries have a default handler**, like `Console`, and so have functions that Java calls. `korvai check --deny Files` rules it out.
- **A deterministic run** panics without a handler inside or around it, as with `readLine`: how long a disk takes is not up to the seed.
- **No `Blocking` in the row.** The effect is `Files`, whoever handles it. The default handler uses the threads for blocking calls, so
  other fibers go on.

## What is promised

The handler in memory must not promise more than a disk does, or tests pass and programs fail.

- **What was written is there for the next read** of the same program. After a power cut it may not be, unless it was [synced](#power-cuts).
- **A write can stop half way,** when the disk is full or the fiber is cancelled. To replace a file so that others see the old or the new one,
  write another file next to it and use `moveFile`. It does this in one step, and fails if the two are on different disks.
- **Two fibers that write to one file at once** leave one of the two texts, or a mixture. An actor for the file avoids that.
- **A pipe can be read and written** like a file, and waits for whoever has its other end. Cancelling ends that. A thread may stay behind until somebody
  comes to that end.
- **Paths** are strings with `/`. Those that do not begin with one start from the folder where the program runs.
- **Whole files only,** up to 2 GB. Larger ones need streams, which are not in the first version, and neither are links, permissions and
  watching a folder.

`withFilesInMemory(files) { ... }` is written in Korvai, with a `Map`. Its folders are those of its files and those that the program creates. It fails
as a disk does: a folder that is missing, one that is not empty, a file that is not there. A test makes thousands of random operations on the disk and
in memory and compares all that they give. What only a real disk has is not there: links, permissions, names that differ only in case, and an end of the
space. To test a full disk, handle `Files` yourself.

## Power cuts

After a write, a system keeps the data in memory for some seconds before it is on the disk. If a program ends or crashes, that loses nothing. If the power goes, it does:
what was written, a part of it, or the name of the file. These do not get to the disk in the order in which the program made them.

- **`syncFile(path)`** waits for the disk. A file without its name is lost as well, so it syncs the folder that the file is in too. Not those above it: after `createFolder("a/b")`, sync `a/b` and then `a`.
- **`replaceText(path, text)`** writes `path.new`, syncs it, moves it to `path` and syncs the folder. Without the first sync, the move can be on the disk before the text is, and then the file is empty.
  Two fibers that do this at once for one file share `path.new`, so use an actor for it. The file is a new one then: what a link leads to stays as it is, and so do permissions of the old one.
- **If a sync fails,** nobody knows what is on the disk, and the next one may not say that again. So write the file again.
- **On Windows** a folder cannot be synced, and `syncFile` leaves that out.
- **What a disk says** is all that a program can know. Some say that data is safe while they still have it in a memory of their own.

`Sync` is an effect of its own, with the one operation `fileSync(path)`. As one more operation of `Files` it would have broken every program that handles `Files` itself. `withFilesInMemory` and
`withFilesOnDisk` handle both. In memory a sync only looks whether the file is there.

### Testing that

`forAllPowerCuts { disk -> ... }` runs its body again and again. `disk.untilCut { ... }` runs a program until the power goes, and `disk.afterCut { ... }` runs one with what is left. The disk is simulated, in Korvai and in memory.

- **When it goes:** before and after each write, move, delete, new folder and sync, and at the end. After a change, the program has not heard yet that it was made. What fails is no step.
- **What is left:** all that was synced. Of the rest, one after the other: nothing, everything, the names of files without what is in them, the other way round, the first quarters, zeros in the middle, and all but one
  name or one file. That is not each combination, as there would be too many: with three files, the loss of two of them alone is not tried.
- **A move is one change.** The file is at its old place or at the new one, and never at both or none. It is on the disk once the folder is that it goes to. Some file systems promise less if the two folders are not the same.
- **`finally` blocks** run after the cut, as after all that ends a body, but each ends where it uses the disk. A real power cut runs none of them. So if one does something else first, such as sending a message, the test sees that, and a real cut would not do it.
- **The power goes once** for each run of the body. What `afterCut` does is not cut again.
- **The body has to do the same each time,** as its steps are counted. What depends on time or on the order of fibers belongs into a [deterministic run](semantics.md), inside or around `untilCut`.
- **After 1000 steps** it gives up, as a program that writes for ever has no last one. `maxSteps` changes that. The time grows with the square of the steps, so a test should make few of them.

A test should say what must never happen, such as paying twice. That something has happened exactly once is more than a program can promise: if the power goes after it wrote that it will pay, and before it does, nobody knows whether it did.

`FilesTest` compares this disk with a real one and with the one in memory, with the same random operations. `PowerCutTest` has what can be lost.

## What breaks

Names in a program come before built-in ones, so an effect `Files` of its own goes on working. A function of its own that is called as a
method and has one of the new names of `Bytes` does not, for a value of type `Bytes`, and such values are new.

## Steps

All are done.

1. `Bytes`, with Java and the codec for clusters
2. The effect, its functions and the default handler, in the compiler, the interpreter and the native binary
3. `withFilesInMemory`, and the same tests run against it and a real folder, so that the two agree
4. The guide and `links.krv` use it

## Tests ask for the disk

`test` has no default handler for `Files`, so a test that forgets one does not compile. Tests of real files say so: `withFilesOnDisk { ... }`,
which has `Blocking` in its row, so `--deny Blocking` finds it. A test can then never delete something by accident. `Console`, `Clock` and `Java` do have default handlers in tests; that would have been one rule less to know.
