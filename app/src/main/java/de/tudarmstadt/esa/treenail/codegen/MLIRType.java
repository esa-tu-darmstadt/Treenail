package de.tudarmstadt.esa.treenail.codegen;

abstract class MLIRType {
  static final MLIRType VOID = new MLIRType() {
    public String toString() { return "()"; }
  };
}
