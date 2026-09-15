package de.tudarmstadt.esa.treenail.codegen;

import static de.tudarmstadt.esa.treenail.codegen.ConstructionContext.ensureBigInteger;
import static java.lang.String.format;
import static java.util.stream.Collectors.joining;

import com.minres.coredsl.analysis.AnalysisContext;
import com.minres.coredsl.analysis.ConstantValue.StatusCode;
import com.minres.coredsl.analysis.CoreDslAnalyzer;
import com.minres.coredsl.analysis.CoreDslConstantExpressionEvaluator;
import com.minres.coredsl.coreDsl.AlwaysBlock;
import com.minres.coredsl.coreDsl.Attribute;
import com.minres.coredsl.coreDsl.CoreDef;
import com.minres.coredsl.coreDsl.Declaration;
import com.minres.coredsl.coreDsl.DeclarationStatement;
import com.minres.coredsl.coreDsl.Declarator;
import com.minres.coredsl.coreDsl.DescriptionContent;
import com.minres.coredsl.coreDsl.Encoding;
import com.minres.coredsl.coreDsl.EntityReference;
import com.minres.coredsl.coreDsl.Expression;
import com.minres.coredsl.coreDsl.ExpressionInitializer;
import com.minres.coredsl.coreDsl.FunctionDefinition;
import com.minres.coredsl.coreDsl.ISA;
import com.minres.coredsl.coreDsl.IndexAccessExpression;
import com.minres.coredsl.coreDsl.Initializer;
import com.minres.coredsl.coreDsl.Instruction;
import com.minres.coredsl.coreDsl.InstructionSet;
import com.minres.coredsl.coreDsl.ListInitializer;
import com.minres.coredsl.coreDsl.NamedEntity;
import com.minres.coredsl.coreDsl.Statement;
import com.minres.coredsl.coreDsl.TypeQualifier;
import com.minres.coredsl.type.AddressSpaceType;
import com.minres.coredsl.type.ArrayType;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.xtext.nodemodel.util.NodeModelUtils;
import org.eclipse.xtext.validation.ValidationMessageAcceptor;

public class LongnailCodegen implements ValidationMessageAcceptor {
  public static final int N_SPACES = 2;

  public String emit(DescriptionContent content) {
    var defs = content.getDefinitions();
    var anaRes = CoreDslAnalyzer.analyze(content, this);

    String isaCode = "";
    for (var isa : defs) {
      isaCode += emitISA(isa, anaRes.results.get(isa));
    }
    return isaCode;
  }

  private static boolean hasAttr(List<Attribute> attrs, String attrName) {
    for (var a : attrs)
      if (a.getAttributeName().equals(attrName))
        return true;

    return false;
  }

  /**
   * Serializes CoreDSL {@code [[...]]} attributes into MLIR discardable
   * attribute-dict entries named {@code coredsl.attr.<name>} so they survive
   * into the emitted IR for downstream passes. {@code [[name]]} becomes a
   * unit attribute, {@code [[name=expr]]} / {@code [[name(a, b)]]} become
   * (arrays of) integer attributes when the parameters are compile-time
   * constants that fit i64, and fall back to the parameter's source text as
   * a string attribute otherwise. {@code enable} is fully consumed by the
   * frontend (it gates emission of the entity) and is not forwarded.
   * Duplicate names keep the first occurrence, so entity-level attributes
   * shadow ISA-level common attributes when callers pass the entity list
   * first.
   */
  @SafeVarargs
  static List<String> coreDslAttrEntries(AnalysisContext ctx,
                                         List<Attribute>... attrLists) {
    var entries = new ArrayList<String>();
    var seen = new HashSet<String>();
    for (var attrs : attrLists) {
      for (var a : attrs) {
        var name = a.getAttributeName();
        if (name.equals("enable") || !seen.add(name))
          continue;
        var params = a.getParameters();
        if (params.isEmpty()) {
          entries.add("coredsl.attr." + name);
          continue;
        }
        var vals = params.stream()
                       .map(p -> attrParamValue(ctx, p))
                       .collect(joining(", "));
        entries.add(format("coredsl.attr.%s = %s", name,
                           params.size() == 1 ? vals : "[" + vals + "]"));
      }
    }
    return entries;
  }

  private static String attrParamValue(AnalysisContext ctx, Expression expr) {
    var res = ctx.isExpressionValueSet(expr)
                  ? ctx.getExpressionValue(expr)
                  : CoreDslConstantExpressionEvaluator.evaluate(ctx, expr);
    // A bare integer literal parses as an i64 IntegerAttr — reject values
    // that would not fit.
    if (res.isValid() && res.getValue().bitLength() <= 63)
      return res.getValue().toString();
    var node = NodeModelUtils.getNode(expr);
    var text = node != null ? NodeModelUtils.getTokenText(node) : "";
    return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
  }

  /** Formats attr-dict entries as `<prefix>{e1, e2}`, or "" if empty. */
  static String attrDictOrEmpty(String prefix, List<String> entries) {
    if (entries.isEmpty())
      return "";
    return prefix + "{" + String.join(", ", entries) + "}";
  }

  private static boolean isEnabled(List<Attribute> attrs, AnalysisContext ctx) {
    for (var a : attrs) {
      if (a.getAttributeName().equals("enable")) {
        assert a.getParameters().size() == 1;
        var expr = a.getParameters().get(0);
        if (ctx.isExpressionValueSet(expr)) {
          var res = ctx.getExpressionValue(expr);
          assert res.isValid() : "Non-constant attribute enable expression";
          return res.getValue().compareTo(BigInteger.ZERO) > 0;
        } else {
          // TODO is there a warning print util?
          System.out.println("WARNING: could not evaluate instruction enable "
                             + "attribute expression. Assuming true!");
          // TODO CoreDslConstantExpressionEvaluator.evaluate(ctx, expr) can not
          // evaluate == expression, annoying
          return true;
        }
      }
    }

    return true;
  }

  private static void appendSuperISAs(InstructionSet isa,
                                      LinkedHashSet<ISA> baseNames) {
    var superType = isa.getSuperType();
    if (superType != null) {
      appendSuperISAs(superType, baseNames);
      baseNames.add(superType);
    }
  }

  private String emitISA(ISA isa, AnalysisContext ctx) {
    var sb = new StringBuilder();

    var types = new ISATypes(ctx);
    sb.append(format("coredsl.isax \"%s\" {\n", isa.getName()));
    var isasToEmit = new LinkedHashSet<ISA>();
    if (isa instanceof InstructionSet instructionSet) {
      appendSuperISAs(instructionSet, isasToEmit);
    } else {
      assert isa instanceof CoreDef
          : "ISA other than InstructionSet and CoreDef";
      var providedISAs = isa.getProvidedInstructionSets();
      for (var providedISA : providedISAs) {
        appendSuperISAs(providedISA, isasToEmit);
        isasToEmit.add(providedISA);
      }
    }
    isasToEmit.add(isa);
    for (var isaToEmit : isasToEmit) {
      for (var stmt : isaToEmit.getArchStateBody()) {
        if (!(stmt instanceof DeclarationStatement)) {
          // Non-declaration statements will always be parameter assignments.
          // Because parameter assignments are always constant expressions, we
          // don't need to emit anything in this case.
          // For multiple assignments in one architectural_state body, only the
          // last is valid. This is the value the frontend will return when
          // evaluating a parameter, regardless of whether the assignment is
          // later in the architectural state section
          continue;
        }
        var declStmt = (DeclarationStatement)stmt;
        var elem =
            emitArchitecturalStateElement(declStmt.getDeclaration(), ctx);
        if (elem != null)
          sb.append(elem.indent(N_SPACES));
      }
    }

    // Because functions, instructions, and always blocks can be overridden,
    // collect them from all ISAs before emitting, overwriting the ones that
    // have more than one definition with the later definition
    // TODO: is it enough to differentiate by instruction name?
    // - Test by redefining instruction with different encoding
    var functionNameMap = new LinkedHashMap<String, FunctionDefinition>();
    for (var isaToEmit : isasToEmit) {
      for (var func : isaToEmit.getFunctions()) {
        functionNameMap.put(func.getName(), func);
      }
    }
    for (var func : functionNameMap.values()) {
      sb.append(emitFunction(func, ctx).indent(N_SPACES));
    }

    var instructionNameMap = new LinkedHashMap<String, Instruction>();
    for (var isaToEmit : isasToEmit) {
      for (var inst : isaToEmit.getInstructions()) {
        instructionNameMap.put(inst.getName(), inst);
      }
    }
    for (var inst : instructionNameMap.values()) {
      // emit only if not disabled via attributes
      if (isEnabled(inst.getAttributes(), ctx))
        sb.append(emitInstruction(inst, ctx,
                                  isa.getCommonInstructionAttributes(), types)
                      .indent(N_SPACES));
    }

    var alwaysNameMap = new LinkedHashMap<String, AlwaysBlock>();
    for (var isaToEmit : isasToEmit) {
      for (var always : isaToEmit.getAlwaysBlocks()) {
        alwaysNameMap.put(always.getName(), always);
      }
    }
    for (var always : alwaysNameMap.values()) {
      // emit only if not disabled via attributes
      if (isEnabled(always.getAttributes(), ctx))
        sb.append(emitAlwaysBlock(always, ctx,
                                  isa.getCommonAlwaysBlockAttributes(), types)
                      .indent(N_SPACES));
    }

    sb.append("}\n");
    return sb.toString();
  }

  private static String qualifierString(boolean isConst, boolean isVolatile) {
    return (isConst ? " const" : "") + (isVolatile ? " volatile" : "");
  }

  // Evaluate the constant initializer of an integer register
  private static BigInteger getInitValue(Initializer init, MLIRIntType type,
                                         AnalysisContext ctx) {
    assert init instanceof ExpressionInitializer
        : "Expected a single value as initializer";
    var cv = ctx.getExpressionValue(((ExpressionInitializer)init).getValue());
    assert cv.getStatus() == StatusCode.success : "Non-constant initializer";
    return ensureBigInteger(cv.getValue(), type);
  }

  private String emitRegister(Declarator dtor, boolean isConst,
                              boolean isVolatile, AnalysisContext ctx,
                              ISATypes types) {
    var type = ctx.getDeclaredType(dtor);
    var init = dtor.getInitializer();

    var protoStr = "local";
    var dimStr = "";
    var initStr = "";
    MLIRType mappedType;
    final boolean isMainReg = hasAttr(dtor.getAttributes(), "is_main_reg");
    final boolean isPC = hasAttr(dtor.getAttributes(), "is_pc");

    if (type.isArrayType()) {
      var arType = (ArrayType)type;
      var elementType = arType.elementType;
      assert !elementType.isArrayType() : "NYI: Multi-dimensional registers";
      assert !isPC : "The program counter must be a single register";

      mappedType = types.mapType(elementType);
      if (isMainReg) {
        assert mappedType instanceof MLIRIntType
            : "The main register file must consist of integers";
        protoStr = "core_x";
      }

      dimStr = format("[%d]", arType.count);
      if (init != null) {
        assert init instanceof ListInitializer
            : "Expected a list of initializers for a register array";
        assert mappedType instanceof MLIRIntType
            : "NYI: Initializers for registers with non-integer elements";
        var intElementType = (MLIRIntType)mappedType;
        initStr = ((ListInitializer)init)
                      .getInitializers()
                      .stream()
                      .map(i -> getInitValue(i, intElementType, ctx).toString())
                      .collect(joining(", ", " = [", "]"));
      }
    } else {
      assert !isMainReg : "The main register file must be a register array";

      mappedType = types.mapType(type);
      if (isPC) {
        assert mappedType instanceof MLIRIntType
            : "The program counter must be an integer";
        protoStr = "core_pc";
      }
      if (init != null) {
        assert mappedType instanceof MLIRIntType
            : "NYI: Struct register initializers";
        initStr = " = " + getInitValue(init, (MLIRIntType)mappedType, ctx);
      }
    }

    // Declarator attributes travel as discardable attrs after the type.
    var attrStr =
        attrDictOrEmpty(" ", coreDslAttrEntries(ctx, dtor.getAttributes()));
    return format("coredsl.register %s%s @%s%s%s : %s%s\n", protoStr,
                  qualifierString(isConst, isVolatile), dtor.getName(), dimStr,
                  initStr, mappedType, attrStr);
  }

  private String emitAddressSpace(Declarator dtor, boolean isConst,
                                  boolean isVolatile, AnalysisContext ctx) {
    assert dtor.getInitializer() == null
        : "Address spaces cannot have initizers";

    var name = dtor.getName();
    var type = ctx.getDeclaredType(dtor);

    assert type.isAddressSpaceType() : "NYI: Single-element address 'spaces'";
    var asType = (AddressSpaceType)type;
    assert asType.elementType.isIntegerType()
        : "NYI: Address spaces with non-integer elements: " +
        asType.elementType;

    var width = asType.elementType.getBitSize();
    var numElements = asType.count;
    var proto = "";
    var addressWidth = -1;
    if (hasAttr(dtor.getAttributes(), "is_main_mem")) {
      proto = "core_mem";
      // Compute the addressWidth via clog2
      // numElements.bitLength() computes: ceil(log2(numElements < 0 ?
      // -numElements : numElements+1))
      // -> we need to subtract 1 first
      addressWidth = numElements.subtract(BigInteger.ONE).bitLength();
    } else if ("CSR".equals(name) && width == 32 &&
               numElements.equals(BigInteger.TWO.pow(12))) {
      // TODO: inspect attributes instead of pattern matching for CSR, however
      // there is currently no attribute defined in CoreDSL to mark CSR
      // registers
      proto = "core_csr";
      addressWidth = 12;
    }
    assert !proto.isEmpty() : "NYI: Custom address spaces";

    final String attrStr =
        attrDictOrEmpty(" ", coreDslAttrEntries(ctx, dtor.getAttributes()));
    return format("coredsl.addrspace %s%s @%s : (ui%d) -> %s%s\n", proto,
                  qualifierString(isConst, isVolatile), name, addressWidth,
                  MLIRIntType.mapType(asType.elementType), attrStr);
  }

  // The architectural state item that an alias refers to. `from` and `to` are
  // the referenced elements, `to` is null for a single element and both are
  // null for the whole item.
  private record AliasTarget(NamedEntity entity, BigInteger from,
                             BigInteger to) {}

  // Resolve the expression an alias is initialized with. The dialect only
  // accepts aliases of registers and address spaces, so aliases of aliases
  // are resolved to the item they eventually refer to.
  private static AliasTarget resolveAlias(Expression expr,
                                          AnalysisContext ctx) {
    if (expr instanceof EntityReference reference) {
      var entity = reference.getTarget();
      if (entity instanceof Declarator dtor && dtor.isAlias())
        return resolveAlias(
            ((ExpressionInitializer)dtor.getInitializer()).getValue(), ctx);
      return new AliasTarget(entity, null, null);
    }

    assert expr instanceof
        IndexAccessExpression : "NYI: Alias of " + expr.getClass();
    var indexExpr = (IndexAccessExpression)expr;
    var target = resolveAlias(indexExpr.getTarget(), ctx);
    var from = ensureBigInteger(
        ctx.getExpressionValue(indexExpr.getIndex()).getValue(), null);
    var to =
        indexExpr.getEndIndex() == null
            ? null
            : ensureBigInteger(
                  ctx.getExpressionValue(indexExpr.getEndIndex()).getValue(),
                  null);
    if (target.from == null)
      return new AliasTarget(target.entity, from, to);

    // The index is relative to the first element of the aliased range
    assert target.to != null : "NYI: Alias of a part of a single element";
    var start = target.from.min(target.to);
    return new AliasTarget(target.entity, start.add(from),
                           to == null ? null : start.add(to));
  }

  private String emitAlias(Declarator dtor, boolean isConst, boolean isVolatile,
                           AnalysisContext ctx) {
    var init = dtor.getInitializer();
    assert init instanceof ExpressionInitializer
        : "An alias must be initialized with an expression";
    var target = resolveAlias(((ExpressionInitializer)init).getValue(), ctx);
    var indexStr = "";
    if (target.from != null)
      indexStr = target.to != null ? format("[%d:%d]", target.from, target.to)
                                   : format("[%d]", target.from);
    var attrStr =
        attrDictOrEmpty(" ", coreDslAttrEntries(ctx, dtor.getAttributes()));
    return format("coredsl.alias%s @%s = @%s%s%s\n",
                  qualifierString(isConst, isVolatile), dtor.getName(),
                  target.entity.getName(), indexStr, attrStr);
  }

  private String emitArchitecturalStateElement(Declaration decl,
                                               AnalysisContext ctx,
                                               ISATypes types) {
    var qual = decl.getQualifiers();
    var isConst = qual.contains(TypeQualifier.CONST);
    var isVolatile = qual.contains(TypeQualifier.VOLATILE);

    var sb = new StringBuilder();
    for (var dtor : decl.getDeclarators()) {
      switch (ctx.getStorageClass(dtor)) {
      case param:
        // Ignore, because all params need to be constant expressions
        // and can therefore just be inserted as hw.constant operations
        break;
      case register:
        sb.append(emitRegister(dtor, isConst, isVolatile, ctx, types));
        break;
      case extern:
        sb.append(emitAddressSpace(dtor, isConst, isVolatile, ctx));
        break;
      case alias:
        sb.append(emitAlias(dtor, isConst, isVolatile, ctx));
        break;
      default:
        assert false : "NYI: Architectural state declaration: " + decl;
        return null;
      }
    }
    if (sb.isEmpty()) {
      // Return null, because otherwise, an empty string with indents is
      // appended to the resulting MLIR
      return null;
    }
    return sb.toString();
  }

  private String emitFunction(FunctionDefinition func, AnalysisContext ctx,
                              ISATypes types) {
    var sb = new StringBuilder();

    Map<NamedEntity, MLIRValue> values = new LinkedHashMap<>();
    Function<Declaration, String> emitParam = (d) -> {
      var dtor = d.getDeclarators().get(0);
      var type = types.mapDeclaredType(dtor);
      var value = new MLIRValue(dtor.getName(), type);
      values.put(dtor, value);
      return format("%s : %s", value, type);
    };
    var parameters =
        func.getParameters().stream().map(emitParam).collect(joining(", "));
    var anaReturnType = ctx.getFunctionSignature(func).getReturnType();
    var returnType = anaReturnType.isVoid()
                         ? ""
                         : format(" -> %s", types.mapType(anaReturnType));
    var body = func.getBody();
    var isExternal = body == null;

    var funcSignature =
        format("func.func %s@%s(%s)%s", isExternal ? "private " : "",
               func.getName(), parameters, returnType);

    // Forward the function's CoreDSL attributes as discardable attributes
    // (func.func places them in a trailing `attributes {...}` clause).
    var attrStr = attrDictOrEmpty(
        " attributes ", coreDslAttrEntries(ctx, func.getAttributes()));

    if (isExternal) {
      // We have a blackbox function here, only emit a function declaration
      sb.append(funcSignature + attrStr + "\n");
      return sb.toString();
    }

    var behavior = emitBehavior(body, ctx, values, types, "return");

    sb.append(funcSignature + attrStr + " {\n")
        .append(behavior.indent(N_SPACES))
        .append("}\n");

    return sb.toString();
  }

  private String emitInstruction(Instruction inst, AnalysisContext ctx,
                                 List<Attribute> commonAttrs, ISATypes types) {
    var sb = new StringBuilder();

    Map<NamedEntity, MLIRValue> values = new LinkedHashMap<>();
    List<String> splitValueDefStmts = new LinkedList<>();
    // Instruction attributes shadow the ISA-level common instruction
    // attributes; both land in the instruction's attribute dict next to
    // lil.enc_immediates.
    var attrEntries =
        coreDslAttrEntries(ctx, inst.getAttributes(), commonAttrs);
    var encoding = emitEncoding(inst.getEncoding(), values, splitValueDefStmts,
                                attrEntries);
    var behavior = emitBehavior(inst.getBehavior(), ctx, values, types);

    sb.append(
        format("coredsl.instruction @%s%s {\n", inst.getName(), encoding));
    for (var s : splitValueDefStmts) {
      sb.append(s.indent(N_SPACES));
    }
    sb.append(behavior.indent(N_SPACES)).append("}\n");

    return sb.toString();
  }

  private String emitEncoding(Encoding encoding,
                              Map<NamedEntity, MLIRValue> values,
                              List<String> splitValueDefStmts,
                              List<String> extraAttrEntries) {
    var encodingFieldSwitch = new EncodingFieldSwitch(values);

    var enc = '(' +
              encoding.getFields()
                  .stream()
                  .map(encodingFieldSwitch::doSwitch)
                  .collect(joining(", ")) +
              ')';

    var attrEntries = new ArrayList<String>();
    attrEntries.add(encodingFieldSwitch.combineSplitValues(splitValueDefStmts));
    attrEntries.addAll(extraAttrEntries);

    return " {" + String.join(", ", attrEntries) + "} " + enc;
  }

  private String emitAlwaysBlock(AlwaysBlock always, AnalysisContext ctx,
                                 List<Attribute> commonAttrs, ISATypes types) {
    var sb = new StringBuilder();

    Map<NamedEntity, MLIRValue> values = new LinkedHashMap<>();
    var behavior = emitBehavior(always.getBehavior(), ctx, values, types);

    // coredsl.always prints its attribute dict after the body region.
    var attrStr = attrDictOrEmpty(
        " ", coreDslAttrEntries(ctx, always.getAttributes(), commonAttrs));

    sb.append(format("coredsl.always @%s {\n", always.getName()))
        .append(behavior.indent(N_SPACES))
        .append("}" + attrStr + "\n");

    return sb.toString();
  }

  private String emitBehavior(Statement behavior, AnalysisContext ctx,
                              Map<NamedEntity, MLIRValue> values,
                              ISATypes types) {
    return emitBehavior(behavior, ctx, values, types, "coredsl.end");
  }
  private String emitBehavior(Statement behavior, AnalysisContext ctx,
                              Map<NamedEntity, MLIRValue> values,
                              ISATypes types, String fallbackTerminator) {
    var sb = new StringBuilder();
    var cc =
        new ConstructionContext(types, values, new AtomicInteger(0), ctx, sb);
    new StatementSwitch(cc).doSwitch(behavior);
    if (!cc.getTerminatorWasEmitted())
      cc.emitLn(fallbackTerminator);
    return sb.toString();
  }

  @Override
  public void acceptError(String message, EObject object,
                          EStructuralFeature feature, int index, String code,
                          String... issueData) {
    System.err.println("[ERR] " + message + " " + object);
  }

  @Override
  public void acceptError(String message, EObject object, int offset,
                          int length, String code, String... issueData) {
    System.err.println("[ERR] " + message + " " + object);
  }

  @Override
  public void acceptInfo(String message, EObject object,
                         EStructuralFeature feature, int index, String code,
                         String... issueData) {
    // System.err.println("[INFO] " + message + " " + object);
  }

  @Override
  public void acceptInfo(String message, EObject object, int offset, int length,
                         String code, String... issueData) {
    // System.err.println("[INFO] " + message + " " + object);
  }

  @Override
  public void acceptWarning(String message, EObject object,
                            EStructuralFeature feature, int index, String code,
                            String... issueData) {
    System.err.println("[WARN] " + message + " " + object);
  }

  @Override
  public void acceptWarning(String message, EObject object, int offset,
                            int length, String code, String... issueData) {
    System.err.println("[WARN] " + message);
  }
}
