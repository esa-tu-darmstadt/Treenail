package de.tudarmstadt.esa.treenail.codegen;

import static java.util.stream.Collectors.joining;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

class MLIRStructType extends MLIRType {
  private final Map<String, MLIRType> members;
  private final String mlirTypeString;

  private static String createStructTypeString(Map<String, MLIRType> members) {
    return members.entrySet()
        .stream()
        .map(member -> member.getKey() + ": " + member.getValue())
        .collect(joining(", ", "!hw.struct<", ">"));
  }

  MLIRStructType(LinkedHashMap<String, MLIRType> members) {
    this.members = Collections.unmodifiableMap(new LinkedHashMap<>(members));
    this.mlirTypeString = createStructTypeString(this.members);
  }

  MLIRType getMemberType(String memberName) {
    assert members.containsKey(memberName);
    return members.get(memberName);
  }

  // The members in declaration order
  Map<String, MLIRType> getMembers() { return members; }

  public String toString() { return mlirTypeString; }
}
