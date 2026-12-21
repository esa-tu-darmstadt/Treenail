# Treenail - CoreDSL frontend for Shortnail

## Setup

Pull in the CoreDSL frontend:
```
$ git submodule update --init
```

Treenail is a standard Gradle project (including the `./gradlew` wrapper):
```
$ gradle build
$ gradle check
$ gradle run --args <path/to/a.core_desc>
$ gradle install
$ ./app/build/install/app/bin/app <path/to/a.core_desc> -o isax.mlir
```

## Tests

The regression tests in `test/` are [lit](https://llvm.org/docs/CommandGuide/lit.html)
tests: each one is a CoreDSL description with `RUN` lines and the expected MLIR
as [FileCheck](https://llvm.org/docs/CommandGuide/FileCheck.html) directives
next to the code they belong to. `gradle check` runs them. They need `lit` as
well as `FileCheck` and `not` from LLVM in the `PATH`:
```
$ gradle check                                # all tests
$ gradle lit -Plit="python3 <llvm>/llvm/utils/lit/lit.py"
$ gradle lit -PlitArgs="--filter structs"     # a single test
```
To add a test, create a `.core_desc` file in `test/`. Descriptions that Treenail
has to reject are in `test/rejected/`.

## License
Treenail is available under the Apache License v2.0, developed as part of the Scale4Edge project.
