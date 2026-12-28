# Command line

```text
{{usage}}
```

## Exit codes

| Code | Meaning |
| --- | --- |
| 0 | All is well |
| 1 | The program was rejected, failed or panicked, or a test failed |
| 2 | The command could not be understood, or there is no such file |

## Errors as JSON

`korvai check --json <file>` prints a list to standard output, which is empty when there are no errors:

```console skip
$ korvai check --json load.krv
[{"file": "load.krv", "line": 3, "column": 36, "message": "query performs Fail[String], but 'load' allows only {Clock}", "fix": "add Fail[String] to the row of 'load', or handle it here"}]
```

| Field | Type | Meaning |
| --- | --- | --- |
| `file` | string | The file with the error, which may be an imported one |
| `line`, `column` | number | Where it is, counting from 1 |
| `message` | string | What is wrong |
| `fix` | string or null | What to do about it, if that is known |

A syntax error is reported alone, because nothing after it can be trusted. Errors in names, and then in types and effects, are reported all at once.

## Denying effects

`korvai check --deny <Effect> <file>` also rejects a program that has that effect where nothing in the program handles it. Give `--deny` several times for several effects.

```console
$ korvai check --deny Clock examples/counter.krv
examples/counter.krv:35:21: error: Actors.spawn performs Clock, which --deny rules out
 35 |   val c = findChild(spawn("sup") { supervisor() }, counterKey, 1.second)
    |                     ^
    = fix: handle Clock here, or do without it
```

- It looks at `main`, the tests of the file and each `entry` that other nodes can start, along with all that they call, in imported modules too.
- A file without `main` is there for others to call, so none of its functions may have the effect.
- An effect that the program handles itself is allowed, such as a `Clock` that stands still.
- What counts is the row: a `main` that declares an effect without performing it is rejected as well.
- If there is no effect of that name, the exit code is 2, so that a misspelt name is noticed.

## Environment

| Variable | Meaning |
| --- | --- |
| `KORVAI_SECRET` | The secret that the nodes of a cluster share, at least 32 characters |
| `KORVAI_HOME` | Used in place of `~/.korvai` |
| `GRAALVM_HOME` | Where GraalVM 25 or later is, for `korvai build --native` |

[Clusters](cluster.md) explains the cluster options.
