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
  // The accessed positions: `from` and, for ranges, `to` are relative to the
  // runtime index `base` if there is one, and absolute positions otherwise.
  record RangeResult(MLIRValue base, BigInteger from, BigInteger to) {
    RangeResult {
      assert base != null || from != null
          : "A range needs an index or a position";
      assert to == null || from != null : "A range needs both of its ends";
      assert !(from instanceof TypedBigInteger);
      assert !(to instanceof TypedBigInteger);
    }

    public String toString() {
      var offsets = to != null     ? format("%d:%d", from, to)
                    : from != null ? from.toString()
                                   : null;
      if (base == null)
        return offsets;
      // The offset of a single position is not printed
      return to != null ? format("%s : %s, %s", base, base.type, offsets)
                        : format("%s : %s", base, base.type);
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
  // - clog2(largest index for which all accessed bits are within the value,
  //   plus one) for bit accesses
  // minOffset and maxOffset are the offsets of the lowest and of the highest
  // accessed bit relative to the index.
  // Returns 0 if there is only a single valid position, i.e. if the verifier
  // does not accept a runtime index at all.
  private static int getIndexWidth(CoreDslType baseType, BigInteger minOffset,
                                   BigInteger maxOffset) {
    BigInteger numPositions;
    if (baseType instanceof ArrayType arrayType) {
      numPositions = BigInteger.valueOf(arrayType.count);
    } else if (baseType instanceof AddressSpaceType addressSpaceType) {
      numPositions = addressSpaceType.count;
    } else {
      var valueWidth = BigInteger.valueOf(baseType.getBitSize());
      var accessWidth = maxOffset.subtract(minOffset).add(BigInteger.ONE);
      assert accessWidth.compareTo(valueWidth) <= 0
          : "Bit range is wider than the accessed value";
      // The valid indices are
      //   max(0, -minOffset) ... (value width - 1 - maxOffset)
      // As the index is unsigned, its width depends on the largest one.
      numPositions = valueWidth.subtract(accessWidth)
                         .add(BigInteger.ONE)
                         .subtract(minOffset.min(BigInteger.ZERO));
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
    var indexWidth =
        getIndexWidth(baseType, isRange ? from.min(to) : BigInteger.ZERO,
                      isRange ? from.max(to) : BigInteger.ZERO);
    if (indexWidth > 0)
      return new RangeResult(
          cc.makeCast(index, MLIRIntType.getType(indexWidth, false)), from, to);
    // Position zero is the only one that is in range, which is what the
    // offsets of a range refer to without an index.
    return new RangeResult(null, isRange ? from : BigInteger.ZERO, to);
  }

  static RangeResult analyze(Expression fromExpr, Expression toExpr,
                             CoreDslType baseType, ConstructionContext cc,
                             ExpressionSwitch exprSwitch) {
    assert fromExpr != null;

    // Single element
    if (toExpr == null) {
      if (cc.isConstant(fromExpr)) {
        return new RangeResult(null, cc.getConstantValue(fromExpr, null), null);
      }
      return makeRuntimeRange(exprSwitch.doSwitch(fromExpr), null, null,
                              baseType, cc);
    }

    // Constant range
    if (cc.isConstant(fromExpr) && cc.isConstant(toExpr)) {
      return new RangeResult(null, cc.getConstantValue(fromExpr, null),
                             cc.getConstantValue(toExpr, null));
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
