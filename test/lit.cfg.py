# -*- Python -*-

import os

import lit.formats

# Configuration file for the 'lit' test runner.

config.name = 'TREENAIL'

# Run the RUN lines with bash, so that pipes and redirections work as usual
config.test_format = lit.formats.ShTest(execute_external=True)

# Each test is a CoreDSL description with its expected MLIR as CHECK lines
config.suffixes = ['.core_desc']

# Descriptions that are only imported or compared to by other tests
config.excludes = ['Inputs']

config.test_source_root = os.path.dirname(__file__)
treenail_root = os.path.dirname(config.test_source_root)
config.test_exec_root = os.path.join(treenail_root, 'app', 'build', 'lit')

# The tests need FileCheck and not from LLVM in the PATH
config.environment['PATH'] = os.environ['PATH']

# `treenail` is the start script that `./gradlew installDist` creates. Select
# another one with `lit -Dtreenail=<path>`.
treenail = lit_config.params.get(
    'treenail',
    os.path.join(treenail_root, 'app', 'build', 'install', 'app', 'bin', 'app'))
if not os.path.isfile(treenail):
    lit_config.fatal("Treenail not found at '%s': run ./gradlew installDist" %
                     treenail)
config.substitutions.append(('%treenail', treenail))
