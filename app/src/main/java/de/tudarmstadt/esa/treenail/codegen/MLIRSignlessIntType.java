package de.tudarmstadt.esa.treenail.codegen;

import java.util.LinkedHashMap;

class MLIRSignlessIntType extends MLIRType {
  int width;

  private static final LinkedHashMap<Integer, MLIRSignlessIntType> types =
      new LinkedHashMap<>();

  private MLIRSignlessIntType(int width) {
    assert width > 0;
    this.width = width;
  }

  public static MLIRSignlessIntType getType(int width) {
    return types.computeIfAbsent(width, MLIRSignlessIntType::new);
  }

  public String toString() { return "i" + width; }
}
