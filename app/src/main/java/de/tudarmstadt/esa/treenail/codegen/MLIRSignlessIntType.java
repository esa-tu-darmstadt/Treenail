package de.tudarmstadt.esa.treenail.codegen;

import java.util.LinkedHashMap;
import java.util.Map;

class MLIRSignlessIntType extends MLIRType {
  private final int width;

  private static final Map<Integer, MLIRSignlessIntType> types =
      new LinkedHashMap<>();

  private MLIRSignlessIntType(int width) {
    assert width > 0;
    this.width = width;
  }

  static MLIRSignlessIntType getType(int width) {
    return types.computeIfAbsent(width, MLIRSignlessIntType::new);
  }

  public String toString() { return "i" + width; }
}
