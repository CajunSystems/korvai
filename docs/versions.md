# Versions

What can break with a new Korvai, and what cannot. **There is no release yet:** 0.5 is what the branch `main` has, and it still changes. What is here holds from the first release on.

| | It can | It cannot |
| --- | --- | --- |
| **0.5.0 to 0.5.1** | fix mistakes and add things | break a program |
| **0.5 to 0.6** | break programs, each time listed [below](#changes) | |
| **1.0 to 1.1** | fix mistakes and add things | break a program |
| **1 to 2** | break programs, each time listed below | |

## What this is about

A program that compiles and works still does so, with the same result. That goes for:

- the language, and everything in the [standard library](https://cajunsystems.github.io/korvai/library/)
- the commands, their options and exit codes, and the fields of `korvai check --json`
- `korvai.toml`
- the classes that `korvai build --library` makes, for the Java programs that call them

It does not go for:

- **Programs that were wrong.** If Korvai took one that breaks a rule of the language, a fix may reject it, also in 0.5.1. So may one for a security problem. Both are listed below.
- **The texts of errors,** which are for people. A program should match an error by its type.
- **What a seed does.** The same seed may take another path in another version. Keep the case that failed as a test, and not only its seed.
- **The classes inside a jar** that is not for Java, the package `korvai.rt`, and how fast something is.
- **Nodes with different versions.** All nodes of a cluster need the same Korvai. Stop all of them to change it.

## When something breaks

- **The list below** has the old and the new way for each change. What still compiles but does something else comes first, as nothing else tells you.
- **The compiler** knows the old way where that is possible, and its `fix` is the new one.
- **Nothing is half gone.** Before 1.0 the old way goes when the new one comes, so there is one way to do a thing. After 1.0 the old one stays until the next first number, and says what to write in its place.

## What a project says

```toml
[project]
name = "orders"
korvai = "0.5"
```

This is the version that it is written for. `korvai new` writes it, and it is for libraries too.

- **An older Korvai** does not take the project, and says which one it needs.
- **A newer one** does. If there are errors then, and programs could break in between, it says so and where the list is:

```text
korvai: the library csv is written for Korvai 0.5; this is 0.6, and https://cajunsystems.github.io/korvai/versions/ has what changed
```

Once all is well with the new one, write its number there.

## The JDK

**JDK 25, from 25.0.3 on.** One before that [can hang](https://bugs.openjdk.org/browse/JDK-8369227), so programs do not start on it. This is for Korvai itself and for the jars that it builds.

- **The oldest one is always a long-term version.** It changes only in a release that may break programs.
- **Newer ones work too.** Every night all tests run on the newest. If one of them has a problem, that is a mistake in Korvai, and not yours.
- **A native executable** needs no JDK. To build one takes GraalVM for JDK 25.0.3 or later.

`korvai --version` prints both versions.

## Changes

### 0.5

The first one with a number that means something. [What is built](https://github.com/CajunSystems/korvai/blob/main/docs/done.md) has what is in it.
