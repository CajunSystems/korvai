# Making a release

`.github/workflows/release.yml` does it for a tag on `main`. What is in the version comes first, in a pull request:

1. In [`versions.md`](versions.md#changes), a heading such as `### 0.5.1` above the last one, and what changed below it. The release on GitHub gets this text. Each change that can break a program has the old and the new way.
2. For a version that may break programs, `VERSION` in `Main.kt`, such as `"0.6"`.

Once that is merged, tag it:

```bash
git tag v0.5.1 origin/main
```

```bash
git push origin v0.5.1
```

Then it takes about half an hour. The workflow:

1. checks that the tag is on `main`, fits `VERSION` and has notes
2. runs all tests, also those in a native executable
3. builds `korvai.zip` and `korvai.tar.gz` for the JVM, and a native one for each of Linux on x64, Linux on ARM and macOS on ARM
4. installs each with `install.sh` on other machines, and makes, runs, tests and builds a project there. Windows gets the zip
5. makes a draft of the release, adds all files and `SHA256SUMS`, and publishes it

If anything fails, nothing is published. Once it is, `install.sh` takes it as the latest.

To try all but the last step, start the workflow by hand. A pull request that changes the build or `install.sh` does that too.

Only `-Prelease=0.5.1` gives a build a full version. `korvai --version` of any other says that it was built from source.
