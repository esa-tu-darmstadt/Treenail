package de.tudarmstadt.esa.treenail.codegen;

class MLIRValue {
  final String name;
  final MLIRType type;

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

  // Get the type of a value that is required to be of struct type
  MLIRStructType getStructType() {
    assert type instanceof
        MLIRStructType : "Expected a struct value, but got " + type;
    return (MLIRStructType)type;
  }

  public String toString() { return "%" + name; }
}
