package de.tudarmstadt.esa.treenail.codegen;

class MLIRValue {
  String name;
  MLIRType type;

  MLIRValue(String name, MLIRType type) {
    this.name = name;
    this.type = type;
  }

  // Get the type of a value that is required to be of integer type
  MLIRIntType getIntType() {
    assert type instanceof
        MLIRIntType : "Expected an integer value, but got " + type;
    return (MLIRIntType)type;
  }

  public String toString() { return "%" + name; }
}
