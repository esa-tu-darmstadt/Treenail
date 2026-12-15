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
  // - clog2(value width - access width + 1) for bit accesses
  // Returns 0 if there is only a single valid position, i.e. if the verifier
  // does not accept a runtime index at all.
  private static int getIndexWidth(CoreDslType baseType,
                                   BigInteger accessWidth) {
    BigInteger numPositions;
    if (baseType instanceof ArrayType)
      numPositions = BigInteger.valueOf(((ArrayType)baseType).count);
    else if (baseType instanceof AddressSpaceType)
      numPositions = ((AddressSpaceType)baseType).count;
    else
      numPositions = BigInteger.valueOf(baseType.getBitSize())
                         .subtract(accessWidth)
                         .add(BigInteger.ONE);
    assert numPositions.signum() > 0 : "Access exceeds the accessed value";
    // bitLength() of n - 1 is clog2(n)
    return numPositions.subtract(BigInteger.ONE).bitLength();
  }

  // Set the runtime index of the range to the given value. Longnail is more
  // restrictive than the frontend: the index value must be a) unsigned and
  // b) not wider than necessary.
  private static void setBase(RangeResult res, MLIRValue value,
                              CoreDslType baseType, BigInteger accessWidth,
                              ConstructionContext cc) {
    var indexWidth = getIndexWidth(baseType, accessWidth);
    // Without a base, the range is relative to position zero, which is the
    // only position that is in range if the index has no bits.
    if (indexWidth > 0)
      res.base = cc.makeCast(value, MLIRIntType.getType(indexWidth, false));
    else if (res.from == null)
      res.from = BigInteger.ZERO;
  }

  static RangeResult analyze(Expression fromExpr, Expression toExpr,
                             CoreDslType baseType, ConstructionContext cc,
                             ExpressionSwitch exprSwitch) {
    assert fromExpr != null;

    var res = new RangeResult();

    // Single element
    if (toExpr == null) {
      if (cc.isConstant(fromExpr)) {
        res.from = cc.getConstantValue(fromExpr, null);
        return res;
      }
      setBase(res, exprSwitch.doSwitch(fromExpr), baseType, BigInteger.ONE, cc);
      return res;
    }

    // Constant range
    if (cc.isConstant(fromExpr) && cc.isConstant(toExpr)) {
      res.from = cc.getConstantValue(fromExpr, null);
      res.to = cc.getConstantValue(toExpr, null);
      return res;
    }

    // [x ± const : x]
    var entity = getEntity(toExpr);
    if (entity != null) {
      var offset = getOffset(fromExpr, entity, cc);
      if (offset != null) {
        res.from = offset;
        res.to = BigInteger.ZERO;
        setBase(res, cc.getOrLoad(entity), baseType,
                offset.abs().add(BigInteger.ONE), cc);
        return res;
      }
    }

    // [x : x ± const]
    entity = getEntity(fromExpr);
    if (entity != null) {
      var offset = getOffset(toExpr, entity, cc);
      if (offset != null) {
        res.from = BigInteger.ZERO;
        res.to = offset;
        setBase(res, cc.getOrLoad(entity), baseType,
                offset.abs().add(BigInteger.ONE), cc);
        return res;
      }
    }

    assert false : ("NYI: more complicated range expressions, such as "
                    + "X[MEM[0] : MEM[0] + 1]");
    return null;
  }
}
