package de.tudarmstadt.esa.treenail.codegen;

import com.minres.coredsl.analysis.AnalysisContext;
import com.minres.coredsl.coreDsl.CompositeTypeDeclaration;
import com.minres.coredsl.coreDsl.EnumTypeDeclaration;
import com.minres.coredsl.coreDsl.ISA;
import com.minres.coredsl.coreDsl.StructTypeDeclaration;
import com.minres.coredsl.coreDsl.TypeQualifier;
import com.minres.coredsl.coreDsl.UnionTypeDeclaration;
import com.minres.coredsl.type.CompositeType;
import com.minres.coredsl.type.CoreDslType;
import java.util.LinkedHashMap;
import java.util.Map;

// Maps the CoreDSL types of an ISA to their MLIR counterparts
class ISATypes {
  private final Map<CompositeTypeDeclaration, MLIRStructType> structTypes =
      new LinkedHashMap<>();

  ISATypes(ISA isa, AnalysisContext ctx) {
    for (var typeDecl : isa.getTypeDeclarations()) {
      if (typeDecl instanceof StructTypeDeclaration structDecl) {
        registerStructType(structDecl, ctx);
      } else if (typeDecl instanceof UnionTypeDeclaration) {
        assert false : "NYI: Unions";
      } else if (typeDecl instanceof EnumTypeDeclaration) {
        assert false : "NYI: Enums";
      }
    }
  }

  private void registerStructType(StructTypeDeclaration structDecl,
                                  AnalysisContext ctx) {
    var members = new LinkedHashMap<String, MLIRType>();
    for (var member : structDecl.getMembers()) {
      assert !member.getQualifiers().contains(TypeQualifier.VOLATILE)
          : "NYI: Volatile struct members";
      for (var dtor : member.getDeclarators()) {
        // Query the type per declarator, as it may differ from the specified
        // type of the declaration (e.g. for array members)
        members.put(dtor.getName(), mapType(ctx.getDeclaredType(dtor)));
      }
    }
    var previous = structTypes.put(structDecl, new MLIRStructType(members));
    assert previous == null : "Redefinition of struct type";
  }

  MLIRStructType mapStructType(CoreDslType type) {
    assert type.isStructType();
    var structType = structTypes.get(((CompositeType)type).declaration);
    assert structType != null : "Referencing unknown struct type";
    return structType;
  }

  MLIRType mapType(CoreDslType type) {
    if (type.isIntegerType()) {
      return MLIRIntType.mapType(type);
    } else if (type.isStructType()) {
      return mapStructType(type);
    }
    assert false : "NYI: Union, array, enum types";
    return null;
  }
}
