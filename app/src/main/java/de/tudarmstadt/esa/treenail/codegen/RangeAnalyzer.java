package de.tudarmstadt.esa.treenail.codegen;

import static java.lang.String.format;

import com.minres.coredsl.coreDsl.EntityReference;
import com.minres.coredsl.coreDsl.Expression;
import com.minres.coredsl.coreDsl.InfixExpression;
import com.minres.coredsl.coreDsl.NamedEntity;
import com.minres.coredsl.type.AddressSpaceType;
import com.minres.coredsl.type.ArrayType;
import com.minres.coredsl.type.CoreDslType;
import com.minres.coredsl.util.TypedBigInteger;
import java.math.BigInteger;

class RangeAnalyzer {
  static class RangeResult {
    MLIRValue base;
    BigInteger from, to;

    public String toString() {
      assert from == null || !(from instanceof TypedBigInteger);
      assert to == null || !(to instanceof TypedBigInteger);

      if (base != null) {
        if (from != null && to != null)
          return format("%s : %s, %d:%d", base, base.type, from, to);

        return format("%s : %s", base, base.type);
      }

      if (from != null && to != null)
        return format("%d:%d", from, to);

      if (from != null)
        return from.toString();

      return "<invalid>";
    }
  }

  private static NamedEntity getEntity(Expression expr) {
    if (!(expr instanceof EntityReference))
      return null;
    return ((EntityReference)expr).getTarget();
  }

  private static BigInteger getOffset(Expression expr, NamedEntity entity,
                                      ConstructionContext cc) {
    if (!(expr instanceof InfixExpression))
      return null;
    var infixExpr = (InfixExpression)expr;
    var opr = infixExpr.getOperator();
    if (!("+".equals(opr) || "-".equals(opr)))
      return null;
    var ent = getEntity(infixExpr.getLeft());
    if (ent == null || ent != entity)
      return null;
    var rhs = infixExpr.getRight();
    if (!cc.isConstant(rhs))
      return null;

    var val = cc.getConstantValue(rhs, null);
    if ("-".equals(opr))
      val = val.negate();
    return val;
  }

  // The dialect verifier limits the width of a runtime index to the number of
  // bits that are needed to address all valid positions of the access:
  // - clog2(number of elements) for registers and address spaces
  // - clog2(number of indices for which all accessed bits are within the
  //   value) for bit accesses
  // minOffset and maxOffset are the offsets of the lowest and of the highest
  // accessed bit relative to the index.
  // Returns 0 if there is only a single valid position, i.e. if the verifier
  // does not accept a runtime index at all.
  private static int getIndexWidth(CoreDslType baseType, BigInteger minOffset,
                                   BigInteger maxOffset) {
    BigInteger numPositions;
    if (baseType instanceof ArrayType) {
      numPositions = BigInteger.valueOf(((ArrayType)baseType).count);
    } else if (baseType instanceof AddressSpaceType) {
      numPositions = ((AddressSpaceType)baseType).count;
    } else {
      // The valid indices are
      //   max(0, -minOffset) ... (value width - 1 - maxOffset)
      // As the index is unsigned, its width depends on the largest one.
      var accessWidth = maxOffset.subtract(minOffset).add(BigInteger.ONE);
      numPositions = BigInteger.valueOf(baseType.getBitSize())
                         .subtract(accessWidth)
                         .add(BigInteger.ONE)
                         .subtract(minOffset.min(BigInteger.ZERO));
      assert accessWidth.compareTo(BigInteger.valueOf(baseType.getBitSize())) <=
          0 : "Bit range is wider than the accessed value";
    }
    // bitLength() of n - 1 is clog2(n)
    return numPositions.subtract(BigInteger.ONE).bitLength();
  }

  // Create the range of an access with a runtime index. `from` and `to` are
  // the offsets of the ends of the range relative to the index, or null if a
  // single element is accessed.
  // Longnail is more restrictive than the frontend: the index value must be
  // a) unsigned and b) not wider than necessary.
  private static RangeResult makeRuntimeRange(MLIRValue index, BigInteger from,
                                              BigInteger to,
                                              CoreDslType baseType,
                                              ConstructionContext cc) {
    final boolean isRange = from != null;
    var res = new RangeResult();
    res.from = from;
    res.to = to;

    var indexWidth =
        getIndexWidth(baseType, isRange ? from.min(to) : BigInteger.ZERO,
                      isRange ? from.max(to) : BigInteger.ZERO);
    if (indexWidth > 0)
      res.base = cc.makeCast(index, MLIRIntType.getType(indexWidth, false));
    else if (!isRange)
      // Position zero is the only one that is in range, which is what the
      // offsets of a range refer to without an index.
      res.from = BigInteger.ZERO;
    return res;
  }

  static RangeResult analyze(Expression fromExpr, Expression toExpr,
                             CoreDslType baseType, ConstructionContext cc,
                             ExpressionSwitch exprSwitch) {
    assert fromExpr != null;

    // Single element
    if (toExpr == null) {
      if (cc.isConstant(fromExpr)) {
        var res = new RangeResult();
        res.from = cc.getConstantValue(fromExpr, null);
        return res;
      }
      return makeRuntimeRange(exprSwitch.doSwitch(fromExpr), null, null,
                              baseType, cc);
    }

    // Constant range
    if (cc.isConstant(fromExpr) && cc.isConstant(toExpr)) {
      var res = new RangeResult();
      res.from = cc.getConstantValue(fromExpr, null);
      res.to = cc.getConstantValue(toExpr, null);
      return res;
    }

    // [x ± const : x]
    var entity = getEntity(toExpr);
    if (entity != null) {
      var offset = getOffset(fromExpr, entity, cc);
      if (offset != null)
        return makeRuntimeRange(cc.getOrLoad(entity), offset, BigInteger.ZERO,
                                baseType, cc);
    }

    // [x : x ± const]
    entity = getEntity(fromExpr);
    if (entity != null) {
      var offset = getOffset(toExpr, entity, cc);
      if (offset != null)
        return makeRuntimeRange(cc.getOrLoad(entity), BigInteger.ZERO, offset,
                                baseType, cc);
    }

    assert false : ("NYI: more complicated range expressions, such as "
                    + "X[MEM[0] : MEM[0] + 1]");
    return null;
  }
}
