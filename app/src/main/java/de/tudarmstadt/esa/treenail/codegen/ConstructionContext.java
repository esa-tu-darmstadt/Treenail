package de.tudarmstadt.esa.treenail.codegen;

import static java.util.stream.Collectors.joining;

import com.minres.coredsl.analysis.AnalysisContext;
import com.minres.coredsl.analysis.CoreDslConstantExpressionEvaluator;
import com.minres.coredsl.coreDsl.Expression;
import com.minres.coredsl.coreDsl.NamedEntity;
import com.minres.coredsl.util.TypedBigInteger;
import java.math.BigInteger;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class ConstructionContext {
  private final Set<NamedEntity> updatedEntities = new LinkedHashSet<>();

  private final ISATypes types;
  private final Map<NamedEntity, MLIRValue> values;
  private final AtomicInteger valueCounter;
  private final AnalysisContext ac;
  private final StringBuilder sb;

  private boolean terminatorWasEmitted = false;

  ConstructionContext(ISATypes types, Map<NamedEntity, MLIRValue> values,
                      AtomicInteger valueCounter, AnalysisContext ac,
                      StringBuilder sb) {
    this.types = types;
    this.values = values;
    this.valueCounter = valueCounter;
    this.ac = ac;
    this.sb = sb;
  }

  boolean isConstant(Expression expr) {
    var constExprEvalRes =
        CoreDslConstantExpressionEvaluator.tryEvaluate(ac, expr);
    return constExprEvalRes.isValid();
  }

  // This method ensures that the return value is a standard `BigInteger`, as
  // the frontend's `TypedBigInteger` has a `toString()` method that is
  // unsuitable for use here.
  static BigInteger ensureBigInteger(BigInteger value, MLIRIntType targetType) {
    if (value == null)
      return null;
    if (value instanceof TypedBigInteger)
      value = new BigInteger(value.toByteArray());

    // Signed type edge case handling
    if (targetType != null && targetType.isSigned && value.signum() > 0 &&
        BigInteger.ONE.shiftLeft(targetType.width - 1).equals(value)) {
      // If value equals minValue, we have to negate the value to make it
      // representable by the target type
      return value.negate();
    }

    return value;
  }

  BigInteger getConstantValue(Expression expr, MLIRIntType type) {
    var constExprEvalRes =
        CoreDslConstantExpressionEvaluator.evaluate(ac, expr);
    assert constExprEvalRes.isValid();
    return ensureBigInteger(constExprEvalRes.getValue(), type);
  }

  boolean hasValue(NamedEntity ent) { return values.containsKey(ent); }

  MLIRValue getValue(NamedEntity ent) { return values.get(ent); }

  void setValue(NamedEntity ent, MLIRValue value) {
    values.put(ent, value);
    updatedEntities.add(ent);
  }

  MLIRValue makeAnonymousValue(MLIRType type) {
    return new MLIRValue(Integer.toString(valueCounter.getAndIncrement()),
                         type);
  }

  // Create a value of the given type with all of its bits set to zero
  MLIRValue makeZero(MLIRType type) {
    if (type instanceof MLIRIntType intType)
      return makeConst(BigInteger.ZERO, intType);

    if (type instanceof MLIRStructType structType) {
      var members = structType.getMembers()
                        .values()
                        .stream()
                        .map(this::makeZero)
                        .map(Object::toString)
                        .collect(joining(", "));
      var res = makeAnonymousValue(type);
      emitLn("%s = hw.struct_create (%s) : %s", res, members, type);
      return res;
    }

    assert false : "No zero value for type " + type;
    return null;
  }

  MLIRValue makeStructExtract(MLIRValue structValue, String memberName) {
    var structType = structValue.getStructType();
    var result = makeAnonymousValue(structType.getMemberType(memberName));
    emitLn("%s = hw.struct_extract %s[\"%s\"] : %s", result, structValue,
           memberName, structType);
    return result;
  }

  MLIRValue makeConst(BigInteger value, MLIRIntType type) {
    assert !(value instanceof TypedBigInteger);
    var result = makeAnonymousValue(type);
    emitLn("%s = hwarith.constant %d : %s", result, value, type);
    return result;
  }

  MLIRValue makeHWConst(BigInteger value, int bitWidth) {
    assert !(value instanceof TypedBigInteger);
    var result = makeAnonymousValue(MLIRSignlessIntType.getType(bitWidth));
    emitLn("%s = hw.constant %d : %s", result, value, result.type);
    return result;
  }

  // Cast the value to the given type. Only integer types can actually be
  // converted, all other types (e.g. structs) must already match.
  MLIRValue makeCast(MLIRValue value, MLIRType type) {
    if (type == value.type)
      return value;

    assert type instanceof MLIRIntType && value.type instanceof MLIRIntType
        : "Cannot cast " +
          value.type + " to " + type;
    var result = makeAnonymousValue(type);
    emitLn("%s = coredsl.cast %s : %s to %s", result, value, value.type, type);
    return result;
  }

  // Create an i1 that is set iff the integer value is not zero
  MLIRValue makeIsNonZero(MLIRValue value) {
    var zero = makeConst(BigInteger.ZERO, value.getIntType());
    var result = makeAnonymousValue(MLIRSignlessIntType.getType(1));
    emitLn("%s = hwarith.icmp ne %s, %s : %s, %s", result, value, zero,
           value.type, zero.type);
    return result;
  }

  // Convert an integer value to the i1 that is expected as condition, which
  // is set iff the value is not zero.
  MLIRValue makeI1Cast(MLIRValue value) {
    // coredsl.cast only accepts single bit values as source of a signless
    // cast, wider values have to be compared to zero
    if (value.getIntType().width > 1)
      return makeIsNonZero(value);

    var result = makeAnonymousValue(MLIRSignlessIntType.getType(1));
    emitLn("%s = coredsl.cast %s : %s to %s", result, value, value.type,
           result.type);
    return result;
  }

  // hwarith.cast converts between hwarith integers and signless integers
  void emitHWArithCast(MLIRValue result, MLIRValue value) {
    emitLn("%s = hwarith.cast %s : (%s) -> %s", result, value, value.type,
           result.type);
  }

  private MLIRValue emitHWArithCast(MLIRValue value, MLIRType type) {
    var result = makeAnonymousValue(type);
    emitHWArithCast(result, value);
    return result;
  }

  // Cast a hwarith value to a signless integer of the given width
  MLIRValue makeSignlessCast(MLIRValue value, int newWidth) {
    assert value.getIntType().width <= newWidth
        : "Possibly unintended truncation";
    return emitHWArithCast(value, MLIRSignlessIntType.getType(newWidth));
  }

  // Cast a signless value to the given hwarith type
  MLIRValue makeHWArithCast(MLIRValue value, MLIRIntType type) {
    assert value.type instanceof MLIRSignlessIntType
        : "Expected a signless value, but got " +
          value.type;
    return emitHWArithCast(value, type);
  }

  // Either get the existing MLIR value that represents a local value or load
  // the value using coredsl.get if it is architectural state
  MLIRValue getOrLoad(NamedEntity entity) {
    var mlirValue = getValue(entity);
    if (mlirValue == null) {
      var type = types.mapDeclaredType(entity);
      mlirValue = makeAnonymousValue(type);
      emitLn("%s = coredsl.get @%s : %s", mlirValue, entity.getName(), type);
    }
    return mlirValue;
  }

  // Counterpart to getOrLoad: Either update the MLIR value that represents a
  // local value or write the value using coredsl.set if the entity is
  // architectural state
  void setOrStore(NamedEntity entity, MLIRValue value) {
    if (hasValue(entity)) {
      setValue(entity, value);
    } else {
      emitLn("coredsl.set @%s = %s : %s", entity.getName(), value, value.type);
    }
  }

  void emit(String format, Object... args) {
    sb.append(String.format(format, args));
  }

  void emitLn(String format, Object... args) {
    emit(format, args);
    sb.append('\n');
  }

  Set<NamedEntity> getUpdatedEntities() {
    return Collections.unmodifiableSet(updatedEntities);
  }

  Map<NamedEntity, MLIRValue> getValues() {
    return Collections.unmodifiableMap(values);
  }

  int getValueCounter() { return valueCounter.get(); }

  boolean getTerminatorWasEmitted() { return terminatorWasEmitted; }

  void setTerminatorWasEmitted() { terminatorWasEmitted = true; }

  AnalysisContext getAnalysisContext() { return ac; }

  ISATypes getTypes() { return types; }

  StringBuilder getStringBuilder() { return sb; }

  // Create a ConstructionContext with a copy of the current value map
  ConstructionContext createDerivedCC() {
    return createDerivedCC(getValueCounter());
  }

  // Like createDerivedCC(), but continue numbering the values at valueCounter,
  // e.g. to not clash with the values of a sibling context
  ConstructionContext createDerivedCC(int valueCounter) {
    return new ConstructionContext(types, new LinkedHashMap<>(values),
                                   new AtomicInteger(valueCounter), ac,
                                   new StringBuilder());
  }

  // This should only be used for contexts gotten from createDerivedCC
  // Useful for operations that we don't know yet whether they are needed or
  // not. These can be emitted into a derived context, which is then merged
  // using this function when we know that the operations are needed in the
  // main context
  void appendDerivedCC(ConstructionContext derived) {
    assert getValueCounter() <= derived.getValueCounter();
    valueCounter.set(derived.getValueCounter());
    // TODO: make this check if all values of values are in derived.values (not
    //  necessarily the same value but same key)
    values.putAll(derived.values);
    emit("%s", derived.sb.toString());
  }
}
