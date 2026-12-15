package de.tudarmstadt.esa.treenail.codegen;

import static de.tudarmstadt.esa.treenail.codegen.LongnailCodegen.N_SPACES;
import static java.util.stream.Collectors.joining;

import com.google.common.collect.Streams;
import com.minres.coredsl.analysis.AnalysisContext;
import com.minres.coredsl.coreDsl.AssignmentExpression;
import com.minres.coredsl.coreDsl.CastExpression;
import com.minres.coredsl.coreDsl.ConcatenationExpression;
import com.minres.coredsl.coreDsl.ConditionalExpression;
import com.minres.coredsl.coreDsl.EntityReference;
import com.minres.coredsl.coreDsl.Expression;
import com.minres.coredsl.coreDsl.FunctionCallExpression;
import com.minres.coredsl.coreDsl.FunctionDefinition;
import com.minres.coredsl.coreDsl.IndexAccessExpression;
import com.minres.coredsl.coreDsl.InfixExpression;
import com.minres.coredsl.coreDsl.IntegerConstant;
import com.minres.coredsl.coreDsl.MemberAccessExpression;
import com.minres.coredsl.coreDsl.NamedEntity;
import com.minres.coredsl.coreDsl.ParenthesisExpression;
import com.minres.coredsl.coreDsl.PostfixExpression;
import com.minres.coredsl.coreDsl.PrefixExpression;
import com.minres.coredsl.coreDsl.util.CoreDslSwitch;
import com.minres.coredsl.type.ArrayType;
import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.eclipse.emf.ecore.EObject;

class ExpressionSwitch extends CoreDslSwitch<MLIRValue> {
  private final AnalysisContext ac;
  private final ConstructionContext cc;
  private final ISATypes types;

  ExpressionSwitch(ConstructionContext cc) {
    this.ac = cc.getAnalysisContext();
    this.cc = cc;
    this.types = cc.getTypes();
  }

  private boolean isBitAccess(IndexAccessExpression access) {
    // It's a bit-level access if we're indexing into a scalar.
    return ac.getExpressionType(access.getTarget()).isIntegerType();
  }

  // The architectural state item whose element(s) are accessed by an index
  // access that is not a bit access
  private NamedEntity getIndexedEntity(IndexAccessExpression access) {
    var target = access.getTarget();
    var targetType = ac.getExpressionType(target);
    assert targetType.isAddressSpaceType() || targetType.isArrayType()
        : "NYI: Index access into a value of type " +
                                                  targetType;
    assert target instanceof EntityReference
        : "NYI: Element access into a temporary object";
    var entity = ((EntityReference)target).getTarget();
    assert !cc.hasValue(entity) : "NYI: Element access into local arrays";
    return entity;
  }

  private RangeAnalyzer.RangeResult analyzeIndex(IndexAccessExpression access) {
    return RangeAnalyzer.analyze(access.getIndex(), access.getEndIndex(),
                                 ac.getExpressionType(access.getTarget()), cc,
                                 this);
  }

  private void emitBitExtract(MLIRValue result, MLIRValue value,
                              RangeAnalyzer.RangeResult index) {
    cc.emitLn("%s = coredsl.bitextract %s[%s] : (%s) -> %s", result, value,
              index, value.type, result.type);
  }

  // The reference to the element(s) of an architectural state item
  private String formatElementRef(NamedEntity entity,
                                  RangeAnalyzer.RangeResult index) {
    // The dialect does not accept an index for a register array with a single
    // element, as there is nothing to select.
    if (ac.getDeclaredType(entity) instanceof ArrayType arrayType &&
        arrayType.count == 1) {
      assert index.base() == null && index.from().signum() == 0 &&
          (index.to() == null || index.to().signum() == 0)
          : "Access exceeds the single element of " + entity.getName();
      return "@" + entity.getName();
    }
    return String.format("@%s[%s]", entity.getName(), index);
  }

  private void emitElementGet(MLIRValue result, NamedEntity entity,
                              RangeAnalyzer.RangeResult index) {
    cc.emitLn("%s = coredsl.get %s : %s", result,
              formatElementRef(entity, index), result.type);
  }

  // An lvalue that is evaluated exactly once, so that its side effects (e.g.
  // `i++` in an index) only happen once even if the lvalue is both read and
  // written, as it is the case for compound assignments, increments and
  // decrements.
  //
  // Nested lvalues need code like this:
  // CoreDSL: "a[b].c[d] = res;"
  // 1. tmp1 = a[b]
  // 2. tmp2 = tmp1.c
  // 3. tmp2[d] = res
  // 4. tmp1.c = tmp2
  // 5. a[b] = tmp1
  // To achieve this, we first descend to the root of the lvalue ("a[b]" in the
  // example). From there, we load the subsequent temporaries (Steps 1-2). As
  // the stores have to be emitted after loading all the temporaries, each
  // level pushes its corresponding store, and store() emits them in reverse
  // order (Steps 3-5).
  // Note that the output MLIR needs to create a new value for each store into
  // a temporary, due to being in SSA form.
  //
  // All indices of the lvalue ("b" and "d") are evaluated before the first
  // load (Step 1), from left to right. Otherwise, the stores would revert a
  // write to "a" that is a side effect of an index, e.g. of a function call.
  //
  // The constructor emits the code that evaluates the lvalue, and store() can
  // only be called once.
  private class Lvalue {
    // Emits the loads that one level of the lvalue needs and registers its
    // store. Returns the value of the level if it is needed, otherwise null.
    private interface Loader {
      MLIRValue load(boolean needsValue);
    }

    // One level of the lvalue, whose indices have been evaluated
    private record Level(MLIRType type, Loader loader) {}

    // Each store writes the given value to its level of the lvalue and returns
    // the value that the store of the enclosing level has to write.
    private final Deque<UnaryOperator<MLIRValue>> stores = new ArrayDeque<>();
    private final MLIRType type;
    private final MLIRValue value;

    // If loadValue is not set, the current value of the lvalue is not loaded,
    // which avoids dead code for plain stores.
    Lvalue(Expression lvalue, boolean loadValue) {
      var level = visit(lvalue);
      type = level.type;
      value = level.loader.load(loadValue);
    }

    // The value of the lvalue before the store
    MLIRValue getValue() {
      assert value != null : "The value was not requested";
      return value;
    }

    // Write the value to the lvalue and return the value that was written,
    // i.e. the given value cast to the type of the lvalue.
    MLIRValue store(MLIRValue newValue) {
      assert !stores.isEmpty() : "The lvalue was already stored";
      var castValue = cc.makeCast(newValue, type);
      var toStore = castValue;
      while (!stores.isEmpty())
        toStore = stores.pop().apply(toStore);
      return castValue;
    }

    // Evaluate the indices of the target of this level first, then the ones
    // of the level itself. The loader of a level always needs the value of
    // its target, as the store of the level inserts the new value into it.
    private Level visit(Expression lvalue) {
      if (lvalue instanceof EntityReference reference)
        return visitEntity(reference.getTarget());
      if (lvalue instanceof MemberAccessExpression memberAccess)
        return visitMemberAccess(memberAccess);
      if (lvalue instanceof IndexAccessExpression access)
        return isBitAccess(access) ? visitBitAccess(access)
                                   : visitElementAccess(access);

      assert false
          : "NYI: Lvalue other than entity, index or member access: " +
            lvalue.getClass();
      return null;
    }

    private Level visitEntity(NamedEntity entity) {
      return new Level(types.mapDeclaredType(entity), needsValue -> {
        stores.push(toStore -> {
          cc.setOrStore(entity, toStore);
          return toStore;
        });
        return needsValue ? cc.getOrLoad(entity) : null;
      });
    }

    private Level visitMemberAccess(MemberAccessExpression memberAccess) {
      var memberName = memberAccess.getDeclarator().getName();
      var target = visit(memberAccess.getTarget());
      return new Level(types.mapExpressionType(memberAccess), needsValue -> {
        var struct = target.loader.load(true);
        stores.push(toStore -> {
          var result = cc.makeAnonymousValue(struct.type);
          cc.emitLn("%s = hw.struct_inject %s[\"%s\"], %s : %s", result, struct,
                    memberName, toStore, struct.type);
          return result;
        });
        return needsValue ? cc.makeStructExtract(struct, memberName) : null;
      });
    }

    private Level visitBitAccess(IndexAccessExpression access) {
      var target = visit(access.getTarget());
      var index = analyzeIndex(access);
      var type = types.mapExpressionType(access);
      return new Level(type, needsValue -> {
        // Insert the bits into the old value, then write back the result
        var oldValue = target.loader.load(true);
        stores.push(toStore -> {
          var result = cc.makeAnonymousValue(oldValue.type);
          cc.emitLn("%s = coredsl.bitset %s[%s] = %s : (%s, %s) -> %s", result,
                    oldValue, index, toStore, oldValue.type, toStore.type,
                    result.type);
          return result;
        });
        if (!needsValue)
          return null;
        var result = cc.makeAnonymousValue(type);
        emitBitExtract(result, oldValue, index);
        return result;
      });
    }

    // The elements of an architectural state item are read and written
    // directly instead of through the value of the whole item.
    private Level visitElementAccess(IndexAccessExpression access) {
      var entity = getIndexedEntity(access);
      var index = analyzeIndex(access);
      var type = types.mapExpressionType(access);
      return new Level(type, needsValue -> {
        stores.push(toStore -> {
          cc.emitLn("coredsl.set %s = %s : %s", formatElementRef(entity, index),
                    toStore, toStore.type);
          return toStore;
        });
        if (!needsValue)
          return null;
        var result = cc.makeAnonymousValue(type);
        emitElementGet(result, entity, index);
        return result;
      });
    }
  }

  // The frontend accepts some operators for other operands than integers (e.g.
  // comparing two structs), for which there is no lowering yet
  private static void assertIntegerOperands(String opr, MLIRValue lhs,
                                            MLIRValue rhs) {
    assert lhs.type instanceof MLIRIntType && rhs.type instanceof MLIRIntType
        : "NYI: Operator '" +
          opr + "' with operands of type " + lhs.type + " and " + rhs.type;
  }

  @Override
  public MLIRValue caseAssignmentExpression(AssignmentExpression assign) {
    var lhs = assign.getTarget();
    var opr = assign.getOperator();
    var rhs = assign.getValue();

    var rhsVal = doSwitch(rhs);
    final boolean isCompound = opr.length() > 1;
    var lvalue = new Lvalue(lhs, isCompound);
    if (isCompound) {
      // It's a compound assignment; it needs the current LHS value.
      var lhsVal = lvalue.getValue();
      assertIntegerOperands(opr, lhsVal, rhsVal);

      var binOpr = opr.substring(0, opr.length() - 1);
      var lhsTy = lhsVal.getIntType();
      var rhsTy = rhsVal.getIntType();

      // The result type of the underlying binary op cannot be queried from the
      // analysis context, so we have to manually compute it again here.
      MLIRIntType type = null;
      switch (binOpr) {
      case "&":
      case "|":
      case "^":
      case "<<":
      case ">>":
        // Easy: The LHS type dictates the result type.
        type = lhsTy;
        break;
      case "+":
        type = MLIRIntType.getAddResultType(lhsTy, rhsTy);
        break;
      case "-":
        type = MLIRIntType.getSubResultType(lhsTy, rhsTy);
        break;
      case "*":
        type = MLIRIntType.getType(lhsTy.width + rhsTy.width,
                                   lhsTy.isSigned | rhsTy.isSigned);
        break;
      case "/":
        type = MLIRIntType.getType(lhsTy.width + (rhsTy.isSigned ? 1 : 0),
                                   lhsTy.isSigned);
        break;
      case "%":
        if (lhsTy.isSigned == rhsTy.isSigned)
          type = MLIRIntType.getType(Math.min(lhsTy.width, rhsTy.width),
                                     lhsTy.isSigned);
        else if (lhsTy.isSigned)
          type =
              MLIRIntType.getType(Math.min(lhsTy.width, rhsTy.width + 1), true);
        else
          type = MLIRIntType.getType(
              Math.min(lhsTy.width, Math.max(1, rhsTy.width - 1)), false);
        break;
      default:
        assert false : "NYI: Unhandled compound assignment operator: " + opr;
      }

      rhsVal =
          emitBinaryOp(cc, binaryOperatorMap.get(binOpr), type, lhsVal, rhsVal);
    }

    return lvalue.store(rhsVal);
  }

  @Override
  public MLIRValue caseIntegerConstant(IntegerConstant konst) {
    var type = MLIRIntType.mapType(ac.getExpressionType(konst));
    var value = cc.getConstantValue(konst, type);
    return cc.makeConst(value, type);
  }

  @Override
  public MLIRValue caseEntityReference(EntityReference reference) {
    var entity = reference.getTarget();
    if (!cc.hasValue(entity) && cc.isConstant(reference)) {
      var declaredType = ac.getDeclaredType(entity);
      assert declaredType.isIntegerType()
          : "NYI: Struct / Array / Union / Enum constants";
      var type = MLIRIntType.mapType(declaredType);
      // If it's a compile-time parameter emit a constant
      return cc.makeConst(cc.getConstantValue(reference, type), type);
    }

    // Otherwise, retrieve the last definition of a local variable or emit a
    // `coredsl.get`.
    return cc.getOrLoad(entity);
  }

  @Override
  public MLIRValue caseIndexAccessExpression(IndexAccessExpression access) {
    // An innocuous `[...]` expression has different lowerings depending on the
    // type of the expression that is indexed into, and the presence of an end
    // index (i.e. it's a range index).
    var result = cc.makeAnonymousValue(types.mapExpressionType(access));
    if (isBitAccess(access)) {
      var target = doSwitch(access.getTarget());
      emitBitExtract(result, target, analyzeIndex(access));
    } else {
      // Otherwise, we are indexing into an arch state item and retrieve one or
      // more elements.
      emitElementGet(result, getIndexedEntity(access), analyzeIndex(access));
    }
    return result;
  }

  private static AbstractMap.SimpleEntry<String, String> m(String coreDsl,
                                                           String mlir) {
    return new AbstractMap.SimpleEntry<String, String>(coreDsl, mlir);
  }
  private static final Map<String, String> binaryOperatorMap = Map.ofEntries(
      m("+", "hwarith.add"), m("-", "hwarith.sub"), m("*", "hwarith.mul"),
      m("/", "hwarith.div"), m("%", "coredsl.mod"), m("&", "coredsl.and"),
      m("&&", "coredsl.and"), m("|", "coredsl.or"), m("||", "coredsl.or"),
      m("^", "coredsl.xor"), m("<<", "coredsl.shift_left"),
      m(">>", "coredsl.shift_right"), m("==", "hwarith.icmp eq"),
      m("!=", "hwarith.icmp ne"), m("<", "hwarith.icmp lt"),
      m("<=", "hwarith.icmp le"), m(">", "hwarith.icmp gt"),
      m(">=", "hwarith.icmp ge"));

  public static MLIRValue emitBinaryOp(ConstructionContext cc, String op,
                                       MLIRType resType, MLIRValue lhs,
                                       MLIRValue rhs) {
    var res = cc.makeAnonymousValue(resType);
    var isICMP = op.startsWith("hwarith.icmp");
    if (op.startsWith("hwarith.") && !isICMP)
      cc.emitLn("%s = %s %s, %s : (%s, %s) -> %s", res, op, lhs, rhs, lhs.type,
                rhs.type, res.type);
    else {
      var immRes =
          isICMP ? cc.makeAnonymousValue(MLIRSignlessIntType.getType(1)) : res;
      cc.emitLn("%s = %s %s, %s : %s, %s", immRes, op, lhs, rhs, lhs.type,
                rhs.type);
      // For backwards compatibility, additionally emit a cast back to ui1
      if (isICMP)
        cc.emitHWArithCast(res, immRes);
    }
    return res;
  }

  private static MLIRValue convertIntToBool(MLIRValue value,
                                            ConstructionContext cc) {
    var valIntType = value.getIntType();
    if (valIntType.isSigned || valIntType.width > 1)
      return cc.makeHWArithCast(cc.makeIsNonZero(value),
                                MLIRIntType.getType(1, false));
    return value;
  }

  @Override
  public MLIRValue caseInfixExpression(InfixExpression expr) {
    var lhs = doSwitch(expr.getLeft());
    var opr = expr.getOperator();
    var type = MLIRIntType.mapType(ac.getExpressionType(expr));
    final boolean isLAnd = "&&".equals(opr);
    final boolean isLOr = "||".equals(opr);
    if (isLAnd || isLOr) {
      var boolLhs = cc.makeI1Cast(lhs);

      var thenCC = cc.createDerivedCC();
      var elseCC = cc.createDerivedCC();
      /*
      The logic for outputting both branches of the short-circuiting if for
      '&&' and '||' is equivalent, but the branches are swapped. Thus, assign
      which construction context to emit a constant result (and which constant
      result) and which emits the evaluation of rhs.
      '&&':
      %result = %scf.if %lhs -> ui1 {
        ; evaluate rhs here
        yield %rhs : ui1
      } else {
        yield 0 : ui1
      }
      '||'
      %result = %scf.if %lhs {
        yield 1 : ui1
      } else {
        ; evaluate rhs here
        yield %rhs : ui1
      }
      */
      BigInteger constValToYield;
      ConstructionContext yieldConstCC;
      ConstructionContext emitRhsCC;
      if (isLAnd) {
        constValToYield = BigInteger.ZERO;
        yieldConstCC = elseCC;
        emitRhsCC = thenCC;
      } else {
        constValToYield = BigInteger.ONE;
        yieldConstCC = thenCC;
        emitRhsCC = elseCC;
      }
      assert yieldConstCC != emitRhsCC;
      var rhs = new ExpressionSwitch(emitRhsCC).doSwitch(expr.getRight());
      var hwarithBoolRhs = convertIntToBool(rhs, emitRhsCC);

      var constToYield = yieldConstCC.makeConst(constValToYield, type);

      var thenRetVal = isLAnd ? hwarithBoolRhs : constToYield;
      var elseRetVal = isLAnd ? constToYield : hwarithBoolRhs;
      return emitConditionalWithSideEffects(cc, boolLhs, thenCC, elseCC,
                                            thenRetVal, elseRetVal);
    }
    var rhs = doSwitch(expr.getRight());
    assertIntegerOperands(opr, lhs, rhs);

    var op = binaryOperatorMap.get(opr);
    assert op != null : "NYI: operator " + opr;
    return emitBinaryOp(cc, op, type, lhs, rhs);
  }

  private static final Map<String, String> unaryOperatorMap = Map.ofEntries(
      m("-", "hwarith.sub"), m("!", "hwarith.icmp eq"), m("~", "coredsl.xor"));

  public static MLIRValue emitIncrementOrDecrement(ConstructionContext cc,
                                                   MLIRValue value,
                                                   boolean decrement) {
    var valueType = value.getIntType();
    var type = MLIRIntType.getType(valueType.width + 1,
                                   valueType.isSigned || decrement);
    var one = cc.makeConst(BigInteger.ONE, MLIRIntType.getType(1, false));
    return emitBinaryOp(cc, binaryOperatorMap.get(decrement ? "-" : "+"), type,
                        value, one);
  }

  @Override
  public MLIRValue casePrefixExpression(PrefixExpression expr) {
    var opr = expr.getOperator();

    var oprndExpr = expr.getOperand();

    if (unaryOperatorMap.containsKey(opr)) {
      var oprnd = doSwitch(oprndExpr);
      // The target dialect don't have unary operations, hence we must construct
      // equivalent binary operations here.
      MLIRValue lhs;
      var type = MLIRIntType.mapType(ac.getExpressionType(expr));
      if ("~".equals(opr)) {
        // To invert the value we need a -1 constant to xor with
        lhs = cc.makeHWConst(BigInteger.ONE.negate(), type.width);
        lhs = cc.makeHWArithCast(lhs, type);
      } else {
        // -x is 0 - x and !x is 0 == x
        lhs = cc.makeConst(BigInteger.ZERO, MLIRIntType.getType(1, false));
      }
      if ("-".equals(opr)) {
        // The width that hwarith.sub infers for its result may differ from
        // the one of the frontend (for single bit operands)
        var subType =
            MLIRIntType.getSubResultType(lhs.getIntType(), oprnd.getIntType());
        var difference =
            emitBinaryOp(cc, unaryOperatorMap.get(opr), subType, lhs, oprnd);
        return cc.makeCast(difference, type);
      }
      return emitBinaryOp(cc, unaryOperatorMap.get(opr), type, lhs, oprnd);
    }

    assert "++".equals(opr) || "--".equals(opr)
        : "Prefix expression is neither increment nor decrement";

    var lvalue = new Lvalue(oprndExpr, true);
    var incrDecr =
        emitIncrementOrDecrement(cc, lvalue.getValue(), "--".equals(opr));
    return lvalue.store(incrDecr);
  }

  @Override
  public MLIRValue casePostfixExpression(PostfixExpression expr) {
    var opr = expr.getOperator();
    assert "++".equals(opr) ||
        "--".equals(opr) : "NYI: Postfix operator: " + opr;

    var lvalue = new Lvalue(expr.getOperand(), true);
    var oprnd = lvalue.getValue();
    lvalue.store(emitIncrementOrDecrement(cc, oprnd, "--".equals(opr)));
    return oprnd;
  }

  @Override
  public MLIRValue caseConcatenationExpression(ConcatenationExpression concat) {
    var parts = concat.getParts();
    assert parts.size() >= 2;

    var head = doSwitch(parts.get(0));
    for (int i = 1; i < parts.size(); ++i) {
      var next = doSwitch(parts.get(i));
      var width = head.getIntType().width + next.getIntType().width;
      head = emitBinaryOp(cc, "coredsl.concat",
                          MLIRIntType.getType(width, false), head, next);
    }

    return head;
  }

  // This method expects the code for the corresponding branches to already be
  // emitted into thenCC and elseCC.
  // Emits the conditional expression and returns the return value of the
  // expression
  static private MLIRValue emitConditionalWithSideEffects(
      ConstructionContext cc, MLIRValue condition, ConstructionContext thenCC,
      ConstructionContext elseCC, MLIRValue thenRetVal, MLIRValue elseRetVal) {
    assert thenRetVal.type == elseRetVal.type;
    var updatedEntities = new LinkedHashSet<NamedEntity>();

    var thenUpdated = thenCC.getUpdatedEntities()
                          .stream()
                          .filter(cc::hasValue)
                          .collect(Collectors.toCollection(LinkedHashSet::new));
    var elseUpdated = elseCC.getUpdatedEntities()
                          .stream()
                          .filter(cc::hasValue)
                          .collect(Collectors.toCollection(LinkedHashSet::new));
    updatedEntities.addAll(thenUpdated);
    updatedEntities.addAll(elseUpdated);

    var thenValues = thenCC.getValues();
    var elseValues = elseCC.getValues();
    var thenYieldValues = updatedEntities.stream()
                              .map(thenValues::get)
                              .collect(Collectors.toCollection(ArrayList::new));
    thenYieldValues.add(thenRetVal);
    var elseYieldValues = updatedEntities.stream()
                              .map(elseValues::get)
                              .collect(Collectors.toCollection(ArrayList::new));
    elseYieldValues.add(elseRetVal);

    var resultTypes = thenYieldValues.stream()
                          .map(v -> v.type)
                          .collect(Collectors.toCollection(ArrayList::new));
    var resultValues = resultTypes.stream()
                           .map(cc::makeAnonymousValue)
                           .collect(Collectors.toCollection(ArrayList::new));
    assert resultValues.size() == updatedEntities.size() + 1;
    // The last value (our return value) will not be set, because
    // updatedEntities has one less element than resultValues
    Streams.forEachPair(updatedEntities.stream(), resultValues.stream(),
                        cc::setValue);

    final String resultTypesStr =
        resultTypes.stream().map(Object::toString).collect(joining(", "));

    thenCC.emitLn(
        "scf.yield %s : %s",
        thenYieldValues.stream().map(Object::toString).collect(joining(", ")),
        resultTypesStr);
    elseCC.emitLn(
        "scf.yield %s : %s",
        elseYieldValues.stream().map(Object::toString).collect(joining(", ")),
        resultTypesStr);
    cc.emitLn(
        "%s = scf.if %s -> (%s) {\n%s} else {\n%s}",
        resultValues.stream().map(Object::toString).collect(joining(", ")),
        condition, resultTypesStr,
        thenCC.getStringBuilder().toString().indent(N_SPACES),
        elseCC.getStringBuilder().toString().indent(N_SPACES));
    return resultValues.getLast();
  }

  @Override
  public MLIRValue caseConditionalExpression(ConditionalExpression expr) {
    var type = types.mapExpressionType(expr);

    var cond = doSwitch(expr.getCondition());
    var cast = cc.makeI1Cast(cond);

    var thenCC = cc.createDerivedCC();
    var elseCC = cc.createDerivedCC();

    var thenResult =
        new ExpressionSwitch(thenCC).doSwitch(expr.getThenExpression());
    var thenRetVal = thenCC.makeCast(thenResult, type);
    var elseResult =
        new ExpressionSwitch(elseCC).doSwitch(expr.getElseExpression());
    var elseRetVal = elseCC.makeCast(elseResult, type);
    var retVal = emitConditionalWithSideEffects(cc, cast, thenCC, elseCC,
                                                thenRetVal, elseRetVal);
    assert retVal.type == type : "Expected a result of type " + type +
                                 ", but got " + retVal.type;
    return retVal;
  }

  @Override
  public MLIRValue caseCastExpression(CastExpression cast) {
    var source = doSwitch(cast.getOperand());
    var type = MLIRIntType.mapType(ac.getExpressionType(cast));
    return cc.makeCast(source, type);
  }

  @Override
  public MLIRValue caseParenthesisExpression(ParenthesisExpression expr) {
    return doSwitch(expr.getInner());
  }

  @Override
  public MLIRValue caseFunctionCallExpression(FunctionCallExpression call) {
    var calleeRef = call.getTarget();
    assert calleeRef instanceof EntityReference : "Indirect call encountered";
    var callee = ((EntityReference)calleeRef).getTarget();
    assert callee instanceof FunctionDefinition;
    var funcTy = ac.getFunctionSignature((FunctionDefinition)callee);

    var args = call.getArguments().stream().map(this::doSwitch).toList();
    var argTys = funcTy.getParamTypes().stream().map(types::mapType).toList();
    var argsCastStr = Streams
                          .zip(args.stream(), argTys.stream(),
                               (arg, ty) -> cc.makeCast(arg, ty))
                          .map(Object::toString)
                          .collect(joining(", "));
    var argTysStr =
        argTys.stream().map(Object::toString).collect(joining(", "));
    var retTy = types.mapType(funcTy.getReturnType());
    var retVal = cc.makeAnonymousValue(retTy);
    cc.emitLn("%sfunc.call @%s(%s) : (%s) -> %s",
              retTy == MLIRType.VOID ? "" : retVal + " = ", callee.getName(),
              argsCastStr, argTysStr, retTy);
    return retVal;
  }

  @Override
  public MLIRValue
  caseMemberAccessExpression(MemberAccessExpression memberAccess) {
    var targetStruct = doSwitch(memberAccess.getTarget());
    var memberName = memberAccess.getDeclarator().getName();
    return cc.makeStructExtract(targetStruct, memberName);
  }

  @Override
  public MLIRValue defaultCase(EObject obj) {
    assert false : "NYI: Unsupported Expression class: " + obj.getClass();
    return null;
  }
}
