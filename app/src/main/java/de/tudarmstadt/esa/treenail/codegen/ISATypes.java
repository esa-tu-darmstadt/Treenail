package de.tudarmstadt.esa.treenail.codegen;

import com.minres.coredsl.analysis.AnalysisContext;
import com.minres.coredsl.coreDsl.CompositeTypeDeclaration;
import com.minres.coredsl.coreDsl.Expression;
import com.minres.coredsl.coreDsl.NamedEntity;
import com.minres.coredsl.coreDsl.TypeQualifier;
import com.minres.coredsl.type.CompositeType;
import com.minres.coredsl.type.CoreDslType;
import java.util.LinkedHashMap;
import java.util.Map;

// Maps the CoreDSL types used by an ISA to their MLIR counterparts
class ISATypes {
  private final AnalysisContext ac;
  // Struct types are created on first use, so that they can be declared in any
  // order and in any (inherited) instruction set
  private final Map<CompositeTypeDeclaration, MLIRStructType> structTypes =
      new LinkedHashMap<>();

  ISATypes(AnalysisContext ac) { this.ac = ac; }

  private MLIRStructType mapStructType(CompositeType type) {
    var structType = structTypes.get(type.declaration);
    if (structType != null)
      return structType;

    var members = new LinkedHashMap<String, MLIRType>();
    for (var member : type.declaration.getMembers()) {
      assert !member.getQualifiers().contains(TypeQualifier.VOLATILE)
          : "NYI: Volatile struct members";
      // Query the type per declarator, as it may differ from the specified type
      // of the declaration
      for (var dtor : member.getDeclarators()) {
        var previous = members.put(dtor.getName(), mapDeclaredType(dtor));
        assert previous == null : "Duplicate member " + dtor.getName() +
                                  " in struct " + type.declaration.getName();
      }
    }
    // This must not use computeIfAbsent, as mapping the member types may add
    // further struct types
    structType = new MLIRStructType(members);
    structTypes.put(type.declaration, structType);
    return structType;
  }

  MLIRType mapDeclaredType(NamedEntity entity) {
    return mapType(ac.getDeclaredType(entity));
  }

  MLIRType mapExpressionType(Expression expr) {
    return mapType(ac.getExpressionType(expr));
  }

  MLIRType mapType(CoreDslType type) {
    if (type.isVoid())
      return MLIRType.VOID;
    if (type.isIntegerType())
      return MLIRIntType.mapType(type);
    if (type.isStructType())
      return mapStructType((CompositeType)type);
    assert false : "NYI: Union, array, enum types: " + type;
    return null;
  }
}
