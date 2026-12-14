package de.tudarmstadt.esa.treenail.codegen;

abstract class MLIRType {
  private static class VoidType extends MLIRType {
    public String toString() { return "()"; }
  }
  public static final MLIRType VOID = new VoidType();
}
