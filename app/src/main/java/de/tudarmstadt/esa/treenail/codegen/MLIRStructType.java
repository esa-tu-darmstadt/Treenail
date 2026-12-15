package de.tudarmstadt.esa.treenail.codegen;

import static java.util.stream.Collectors.joining;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

class MLIRStructType extends MLIRType {
  private final Map<String, MLIRType> members;
  private final String mlirTypeString;

  // The order of the given members determines their order in the struct.
  // Types are compared by identity, so only ISATypes creates struct types: one
  // per CoreDSL struct.
  MLIRStructType(Map<String, MLIRType> members) {
    this.members = Collections.unmodifiableMap(new LinkedHashMap<>(members));
    this.mlirTypeString =
        members.entrySet()
            .stream()
            .map(member -> member.getKey() + ": " + member.getValue())
            .collect(joining(", ", "!hw.struct<", ">"));
  }

  MLIRType getMemberType(String memberName) {
    assert members.containsKey(memberName)
        : "No member " +
        memberName + " in " + this;
    return members.get(memberName);
  }

  // The members in declaration order
  Map<String, MLIRType> getMembers() { return members; }

  public String toString() { return mlirTypeString; }
}
