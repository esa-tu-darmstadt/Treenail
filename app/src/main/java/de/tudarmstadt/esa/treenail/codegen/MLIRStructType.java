package de.tudarmstadt.esa.treenail.codegen;

import static java.util.stream.Collectors.joining;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

class MLIRStructType extends MLIRType {
  private final LinkedHashMap<String, MLIRType> members;
  private final String mlirTypeString;

  private static String
  createStructTypeString(LinkedHashMap<String, MLIRType> members) {
    return members.entrySet()
        .stream()
        .map(member -> member.getKey() + ": " + member.getValue())
        .collect(joining(", ", "!hw.struct<", ">"));
  }

  MLIRStructType(LinkedHashMap<String, MLIRType> members) {
    this.members = members;
    this.mlirTypeString = createStructTypeString(members);
  }

  public MLIRType getMemberType(String memberName) {
    assert members.containsKey(memberName);
    return members.get(memberName);
  }

  public Map<String, MLIRType> getMembers() {
    return Collections.unmodifiableMap(members);
  }

  public String toString() { return mlirTypeString; }
}
