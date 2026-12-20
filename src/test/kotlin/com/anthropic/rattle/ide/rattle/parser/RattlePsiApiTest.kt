package com.anthropic.rattle.ide.rattle.parser

import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*

/** The accessors of the tree: what the later stages read instead of looking at tokens. */
class RattlePsiApiTest : RattleSyntaxTestCase() {
    fun testFunctions() {
        val function = parseValid(
            """
            #[test] pub(crate) const async unsafe extern "C" fn run<'a, T: Copy, const N: usize>(&'a mut self, mut a: T, (b, c): (u8, u8)) -> [T; N]
                where T: Clone
                requires { a ≤ 1 }
                ensures* done { ⊤ }
            { a }
            """.trimIndent(),
        ).items.single() as RattleFnItem
        assertEquals("run", function.name)
        assertTrue(function.isConst && function.isAsync && function.isUnsafe && function.isExtern && function.isTest)
        assertFalse(function.isSafe || function.isAsm || function.isFinal)
        assertEquals("C", function.abi)
        assertTrue(function.visibility!!.isCrate)
        assertEquals(listOf("'a", "T", "N"), function.typeParamList!!.allParams.map { it.name })
        assertEquals(listOf("T"), function.typeParams.map { it.name })

        val self = function.selfParam!!
        assertTrue(self.isRef && self.isMut && !self.isPinned)
        assertEquals("'a", self.lifetime?.referenceName)
        assertNull(self.typeRef)
        assertEquals(listOf("mut a", "(b, c)"), function.valueParams.map { it.pat?.text })
        assertEquals(listOf("T", "(u8, u8)"), function.valueParams.map { it.typeRef?.text })
        assertTrue(function.valueParams.all { it.isFnParam })
        val array = function.retType!!.typeRef as RattleArrayType
        assertEquals("T" to "N", array.typeRef?.text to array.length?.text)
        assertEquals("T: Clone", function.whereClause!!.predicates.single().text)
        assertEquals(listOf("requires" to false, "ensures" to true), function.contractClauses.map { it.clauseKind to it.isStarred })
        assertEquals(listOf(null, "done"), function.contractClauses.map { it.labelIdentifier?.text })
        assertEquals(function, function.contractClauses[0].contractBody?.owner)
        assertEquals("a", function.block!!.tailExpr?.text)

        val forms = parseValid("impl S { fn a(self) {} fn b(mut self: Box<Self>) {} fn c(&pin mut self) {} fn d(pin self) {} fn e(x: u8); }")
            .findAll<RattleFnItem>()
        assertEquals(listOf(false, false, true, false, null), forms.map { it.selfParam?.isRef })
        assertEquals(listOf(false, true, true, false, null), forms.map { it.selfParam?.isMut })
        assertEquals(listOf(false, false, true, true, null), forms.map { it.selfParam?.isPinned })
        assertEquals("Box<Self>", forms[1].selfParam?.typeRef?.text)
        assertEquals("self", forms[0].selfParam?.name)
        assertNull(forms[4].block)
    }

    fun testTypesAndTheirMembers() {
        val file = parseValid(
            """
            pub struct Point<T> where T: Copy { pub x: T, pin y: T, ghost ok: { IsOk x } }
            struct Pair(pub u8, pin Other);
            struct Unit;
            enum Kind { Plain, Tuple(u8), Named { a: u8 }, Valued = 1 << 2 }
            unsafe trait Shape<T>: Sized + 'static { type Item: Copy = u8; const N: usize; fn area(&self); }
            impl<T> !Send for Point<T> {}
            pub impl Ord for [u8] as BySize { fn cmp(&self) {} }
            impl a::Point<u8> { ghost Value = { ⊤ }; }
            type Alias<T>: Bound where T: A = Vec<T> where T: B;
            static mut COUNT: u32 = 0;
            const _: () = ();
            mod inline { fn f() {} }
            #[path = "x.rt"] mod file;
            extern crate alloc as heap;
            unsafe extern "C" { fn puts(s: *const u8) -> i32; }
            ghost total: { Type 0 } = { ⊤ };
            """.trimIndent(),
        )
        val point = file.items[0] as RattleStructItem
        assertEquals(listOf("x", "y", "ok"), point.fields.map { it.name })
        assertEquals(listOf(false, true, false), point.fields.map { it.isPinned })
        assertEquals(listOf(false, false, true), point.fields.map { it.isGhost })
        assertEquals(listOf("T", "T", null), point.fields.map { it.typeRef?.text })
        assertEquals("{ IsOk x }", point.fields[2].contractBody?.text)
        assertTrue(point.fields[0].visibility!!.isPublic)
        assertEquals(point, point.fields[0].owner)
        assertNotNull(point.whereClause)

        val pair = file.items[1] as RattleStructItem
        assertEquals(listOf("u8", "Other"), pair.tupleFields!!.fields.map { it.typeRef?.text })
        assertEquals(listOf(0, 1), pair.tupleFields!!.fields.map { it.index })
        assertEquals(listOf(false, true), pair.tupleFields!!.fields.map { it.isPinned })
        assertFalse(pair.isUnit)
        assertTrue((file.items[2] as RattleStructItem).isUnit)

        val kind = file.items[3] as RattleEnumItem
        assertEquals(listOf(true, false, false, true), kind.variants.map { it.isUnit })
        assertEquals("u8", kind.variants[1].tupleFields?.fields?.single()?.typeRef?.text)
        assertEquals("a", kind.variants[2].fields.single().name)
        assertEquals("1 << 2", kind.variants[3].discriminant?.text)
        assertEquals(kind, kind.variants[0].enumItem)

        val shape = file.items[4] as RattleTraitItem
        assertTrue(shape.isUnsafe)
        assertEquals(listOf("Sized", "'static"), shape.superTraitBounds!!.bounds.map { it.text })
        assertEquals(listOf("Item", "N", "area"), shape.members.map { (it as RattleNamedElement).name })
        val item = shape.members[0] as RattleTypeAliasItem
        assertEquals("Copy" to "u8", item.bounds?.text to item.typeRef?.text)

        val negative = file.items[5] as RattleImplItem
        assertTrue(negative.isNegative)
        assertEquals("Send" to "Point<T>", negative.traitRef?.text to negative.typeRef?.text)
        assertEquals("Point", negative.targetName)
        assertNull(negative.name)
        val named = file.items[6] as RattleImplItem
        assertEquals("BySize", named.name)
        assertEquals(RattleImplItem.SLICE_STRUCT_NAME, named.targetName)
        assertEquals("impl Ord for RefSlice", named.targetDisplayName)
        val inherent = file.items[7] as RattleImplItem
        assertNull(inherent.traitRef)
        assertEquals("Point", inherent.targetName)
        assertEquals("{ ⊤ }", (inherent.members.single() as RattleGhostItem).valueBody?.text)

        val alias = file.items[8] as RattleTypeAliasItem
        assertEquals("Vec<T>", alias.typeRef?.text)
        assertEquals(listOf("where T: A", "where T: B"), alias.whereClauses.map { it.text })
        val count = file.items[9] as RattleStaticItem
        assertTrue(count.isMut)
        assertEquals("u32" to "0", count.typeRef?.text to count.expr?.text)
        val anonymous = file.items[10] as RattleConstItem
        assertNull(anonymous.name)
        assertEquals("()", anonymous.expr?.text)
        assertTrue((file.items[11] as RattleModItem).isInline)
        val module = file.items[12] as RattleModItem
        assertFalse(module.isInline)
        assertEquals("x.rt", module.pathAttributeValue)
        val crate = file.items[13] as RattleExternCrateItem
        assertEquals("alloc" to "heap", crate.crateName to crate.name)
        val foreign = file.items[14] as RattleExternBlock
        assertTrue(foreign.isUnsafe)
        assertEquals("C", foreign.abi)
        assertEquals("puts", (foreign.members.single() as RattleFnItem).name)
        val ghost = file.items[15] as RattleGhostItem
        assertEquals("{ Type 0 }" to "{ ⊤ }", ghost.typeBody?.text to ghost.valueBody?.text)
    }

    fun testPathsAndImports() {
        val path = (expr("a::b::<T, 'x, 4>::c") as RattlePathExpr).path!!
        assertEquals("c", path.referenceName)
        assertEquals("a::b::<T, 'x, 4>", path.qualifier?.text)
        assertEquals("b", path.qualifier?.referenceName)
        val arguments = path.qualifier!!.typeArgumentList!!
        assertEquals(listOf("T"), arguments.typeArguments.map { it.text })
        assertEquals(listOf("'x"), arguments.lifetimeArguments.map { it.text })
        assertEquals(listOf("4"), arguments.constArguments.map { it.expr?.text })
        assertEquals(3, arguments.arguments.size)
        assertEquals("a", path.basePath.text)
        assertEquals(path, path.qualifier?.parentPath)
        assertTrue(path.basePath.isPlainName && !path.isPlainName)

        val qualified = (expr("<T as a::Trait>::f") as RattlePathExpr).path!!
        assertNull(qualified.qualifier)
        assertEquals("T" to "a::Trait", qualified.typeQualifier?.typeRef?.text to qualified.typeQualifier?.traitRef?.text)
        assertTrue(((expr("::a::b") as RattlePathExpr).path!!.basePath).hasColonColon)
        assertEquals(listOf("crate", "super", "self", "Self"), listOf("crate::a", "super::a", "self::a", "Self::a").map {
            (expr(it) as RattlePathExpr).path!!.basePath.also { base -> assertTrue(base.isKeyword) }.referenceName
        })

        val sugar = (type("Fn<l>(A, B) -> C") as RattlePathType).path!!
        assertEquals(listOf("A", "B"), sugar.fnSugarArgs!!.typeRefs.map { it.text })
        assertEquals("C", sugar.retType?.typeRef?.text)
        assertEquals("l", sugar.typeArgumentList?.typeArguments?.single()?.text)
        val bindings = (type("Iterator<Item = u8, Other<'a>: Copy>") as RattlePathType).path!!.typeArgumentList!!.assocTypeBindings
        assertEquals(listOf("Item", "Other"), bindings.map { it.name })
        assertEquals("u8" to null, bindings[0].typeRef?.text to bindings[0].bounds?.text)
        assertEquals("Copy" to "<'a>", bindings[1].bounds?.text to bindings[1].typeArgumentList?.text)

        val use = parseValid("pub use a::b::{self, c as d, e::*, f::{g, h as _}, i};").items.single() as RattleUseItem
        val tree = use.useTree!!
        assertEquals("a::b", tree.path?.text)
        assertFalse(tree.isLeaf || tree.isStar)
        val trees = tree.useGroup!!.useTrees
        assertEquals(listOf("b", "d", null, null, "i"), trees.map { it.importedName })
        assertEquals(listOf(true, false, false, false, false), trees.map { it.isSelf })
        assertEquals(listOf(false, false, true, false, false), trees.map { it.isStar })
        assertEquals("c" to "d", trees[1].path?.text to trees[1].alias?.name)
        assertEquals(tree, trees[2].parentUseTree)
        val nested = trees[3].useGroup!!.useTrees
        assertEquals(listOf("g", null), nested.map { it.importedName })
        assertTrue(nested[1].alias!!.isUnderscore)
        assertTrue(use.visibility!!.isPublic)
        assertEquals("b", (parseValid("use ::a::b;").items.single() as RattleUseItem).useTree?.importedName)
    }

    fun testGenericsAndBounds() {
        val function = parseValid(
            "fn f<'a: 'b, T: Copy + ?Sized = u8, const N: usize = 4, const M: u8 = { 1 }, level l>() where for<'c> &'c T: Into<u8>, 'a: 'static, l >= 1 logic l {}",
        ).items.single() as RattleFnItem
        val params = function.typeParamList!!
        assertEquals(listOf("'a"), params.lifetimeParams.map { it.name })
        assertEquals("'b", params.lifetimeParams[0].bounds?.bounds?.single()?.lifetime?.text)
        val t = params.typeParams.single()
        assertEquals(listOf("Copy", "Sized"), t.bounds!!.bounds.map { it.traitRef?.text })
        assertEquals(listOf(false, true), t.bounds!!.bounds.map { it.isMaybe })
        assertEquals("u8", t.defaultType?.text)
        assertEquals(listOf("usize" to "4", "u8" to "{ 1 }"), params.constParams.map { it.typeRef?.text to it.defaultValue?.text })
        assertEquals(listOf("l"), params.levelParams.map { it.name })

        val where = function.whereClause!!
        val first = where.predicates[0]
        assertEquals(listOf("'c"), first.forLifetimes!!.lifetimeParams.map { it.name })
        assertEquals("&'c T" to "Into<u8>", first.typeRef?.text to first.bounds?.text)
        assertEquals("'a" to null, where.predicates[1].lifetime?.text to where.predicates[1].typeRef)
        assertEquals("l" to "1", where.levelBounds.single().levelName to where.levelBounds.single().bound?.text)
        assertEquals("l", where.logicPred?.levelName)

        val captures = (type("impl Fn() + use<'a, T>") as RattleImplType).bounds!!.bounds[1]
        assertTrue(captures.isUseBound)
        assertNull(captures.traitRef)
        assertEquals(listOf("'a", "T"), captures.useCaptures.map { it.text })
        val higher = (type("dyn for<'a> Trait<'a>") as RattleDynType).bounds!!.bounds.single()
        assertEquals("'a" to "Trait<'a>", higher.forLifetimes?.lifetimeParams?.single()?.name to higher.traitRef?.text)
    }

    fun testTypes() {
        val reference = type("&'a pin mut T") as RattleRefType
        assertTrue(reference.isMut && reference.isPinned)
        assertEquals("'a" to "T", reference.lifetime?.text to reference.typeRef?.text)
        assertTrue((type("&'static str") as RattleRefType).lifetime!!.isStatic)
        assertTrue((type("&'_ str") as RattleRefType).lifetime!!.isAnonymous)
        val pointer = type("*const T") as RattlePtrType
        assertTrue(pointer.isConst && !pointer.isMut)
        assertTrue((type("()") as RattleTupleType).isUnit)
        assertEquals(listOf("A", "B"), (type("(A, B)") as RattleTupleType).typeRefs.map { it.text })
        assertEquals("A", (type("(A)") as RattleParenType).typeRef?.text)
        val function = type("for<'a> unsafe extern \"C\" fn(&'a A, name: B) -> C") as RattleFnPtrType
        assertTrue(function.isUnsafe)
        assertEquals("C", function.abi)
        assertEquals(listOf(null, "name"), function.params.map { it.nameElement?.text })
        assertEquals(listOf("&'a A", "B"), function.params.map { it.typeRef?.text })
        assertEquals("C", function.retType?.typeRef?.text)
        assertEquals("'a", function.forLifetimes?.lifetimeParams?.single()?.name)
        assertTrue(type("!") is RattleNeverType && type("_") is RattleInferType)
        assertEquals("m", (type("m![u8]") as RattleMacroType).macroCall?.macroName)
        assertEquals(RattleMacroContext.TYPE, (type("m![u8]") as RattleMacroType).macroCall?.context)
    }

    fun testPatterns() {
        val binding = pat("ref pin mut x") as RattlePatBinding
        assertTrue(binding.isRef && binding.isMut && binding.isPinned)
        assertEquals("x", binding.name)
        assertEquals("pin", (pat("pin") as RattlePatBinding).name)
        assertFalse((pat("pin") as RattlePatBinding).isPinned)
        val at = pat("whole @ Some(_)") as RattlePatBinding
        assertEquals("whole" to "Some(_)", at.name to at.subPat?.text)
        val literal = pat("-1") as RattlePatLiteral
        assertTrue(literal.isNegative)
        assertEquals(RattleLiteralKind.INTEGER, literal.literal?.kind)
        val range = pat("0..=MAX") as RattlePatRange
        assertTrue(range.isInclusive && range.start is RattlePatLiteral && range.end is RattlePatPath)
        assertNull((pat("..9") as RattlePatRange).start)
        assertTrue((pat("&mut x") as RattlePatRef).isMut)
        assertEquals(listOf("a", "..", "b"), (pat("(a, .., b)") as RattlePatTuple).pats.map { it.text })
        assertTrue((pat("[a, ..]") as RattlePatSlice).pats[1] is RattlePatRest)
        assertEquals(listOf("A", "B"), (pat("A | B") as RattlePatOr).pats.map { it.text })
        assertEquals(1, (pat("| A") as RattlePatOr).pats.size)
        assertEquals("a::B" to listOf("x", "_"), (pat("a::B(x, _)") as RattlePatTupleStruct).let { it.path?.text to it.pats.map { p -> p.text } })

        val struct = pat("Point { x, y: 0, ref mut z, 0: w, .. }") as RattlePatStruct
        assertTrue(struct.hasRest)
        assertEquals(listOf("x", "y", "z", "0"), struct.fields.map { it.fieldName })
        assertEquals(listOf(true, false, true, false), struct.fields.map { it.isShorthand })
        assertEquals(listOf("x", "0", "ref mut z", "w"), struct.fields.map { it.pat?.text })
        assertTrue(struct.fields[2].binding!!.isFieldShorthand && struct.fields[2].binding!!.isMut)
        assertEquals(struct, struct.fields[0].patStruct)
        assertEquals(listOf("x", "z", "w"), bindingsOf(struct).map { it.name })
        assertEquals(RattleMacroContext.PAT, (pat("m!(x)") as RattlePatMacro).macroCall?.context)
    }

    fun testOperatorsAndPostfixExpressions() {
        val shift = expr("a >>= b >> c") as RattleBinaryExpr
        assertEquals(RattleTokenTypes.SHR_EQ, shift.operatorType)
        assertTrue(shift.isCompoundAssignment && !shift.isAssignment)
        assertEquals(RattleTokenTypes.SHR, (shift.right as RattleBinaryExpr).operatorType)
        assertEquals(">>", (shift.right as RattleBinaryExpr).operatorElement?.text)
        val operators = listOf("a && b", "a || b", "a >= b", "a << b", "a <<= b", "a <= b", "a = b", "a & b", "a | b", "a > b")
        assertEquals(
            listOf(
                RattleTokenTypes.AND_AND, RattleTokenTypes.OR_OR, RattleTokenTypes.GE, RattleTokenTypes.SHL, RattleTokenTypes.SHL_EQ,
                RattleTokenTypes.LE, RattleTokenTypes.EQ, RattleTokenTypes.AND, RattleTokenTypes.OR, RattleTokenTypes.GT,
            ),
            operators.map { (expr(it) as RattleBinaryExpr).operatorType },
        )
        assertTrue((expr("a && b") as RattleBinaryExpr).isLazy)
        assertEquals("a" to "b", (expr("a + b") as RattleBinaryExpr).let { it.left?.text to it.right?.text })

        assertEquals(RattleTokenTypes.MINUS, (expr("-a") as RattleUnaryExpr).operatorType)
        assertTrue((expr("*a") as RattleUnaryExpr).isDeref)
        val borrows = listOf("&a", "&mut a", "&pin mut a", "&pin const a", "&raw const a", "&raw mut a").map { expr(it) as RattleBorrowExpr }
        assertEquals(listOf(false, true, true, false, false, true), borrows.map { it.isMut })
        assertEquals(listOf(false, false, true, true, false, false), borrows.map { it.isPinned })
        assertEquals(listOf(false, false, false, false, true, true), borrows.map { it.isRaw })
        assertTrue(borrows.all { it.expr?.text == "a" })

        val ranges = listOf("a..b", "a..=b", "a..", "..b", "..").map { expr(it) as RattleRangeExpr }
        assertEquals(listOf("a", "a", "a", null, null), ranges.map { it.start?.text })
        assertEquals(listOf("b", "b", null, "b", null), ranges.map { it.end?.text })
        assertEquals(listOf(false, true, false, false, false), ranges.map { it.isInclusive })
        assertEquals("a" to "u8", (expr("a as u8") as RattleCastExpr).let { it.expr?.text to it.typeRef?.text })

        val call = expr("f(a, b)") as RattleCallExpr
        assertEquals("f" to listOf("a", "b"), call.callee?.text to call.args.map { it.text })
        val method = expr("a.b().get::<T>(c)") as RattleMethodCallExpr
        assertEquals("get", method.methodName)
        assertEquals("a.b()", method.receiver?.text)
        assertEquals("T", method.typeArgumentList?.typeArguments?.single()?.text)
        assertEquals(listOf("c"), method.args.map { it.text })
        val field = expr("pair.0.name") as RattleFieldExpr
        assertEquals("name" to null, field.fieldName to field.tupleIndex)
        assertEquals(0, (field.receiver as RattleFieldExpr).tupleIndex)
        val index = expr("a[i + 1]") as RattleIndexExpr
        assertEquals("a" to "i + 1", index.base?.text to index.index?.text)
        assertEquals("a", (expr("a?") as RattleTryExpr).expr?.text)
        assertEquals("a", (expr("a.await") as RattleAwaitExpr).expr?.text)
        assertTrue(((expr("_ = a") as RattleBinaryExpr).left) is RattleUnderscoreExpr)
    }

    fun testLiteralsStructsAndCollections() {
        fun literal(text: String) = expr(text) as RattleLitExpr
        assertEquals(
            listOf(
                RattleLiteralKind.INTEGER, RattleLiteralKind.FLOAT, RattleLiteralKind.STRING, RattleLiteralKind.BYTE_STRING,
                RattleLiteralKind.C_STRING, RattleLiteralKind.CHAR, RattleLiteralKind.BYTE, RattleLiteralKind.BOOL,
            ),
            listOf("1", "1.5", "\"s\"", "b\"s\"", "c\"s\"", "'c'", "b'c'", "true").map { literal(it).kind },
        )
        assertEquals(listOf("u8", "f32", "f64", null, "usize"), listOf("1u8", "1f32", "1.5e3f64", "0x1f", "0b1_usize").map { literal(it).suffix })
        assertEquals(31, literal("0x1f").integerValue?.toInt())
        assertEquals("a\\n", literal("\"a\\n\"").quotedText)
        assertTrue(literal("r#\"a\"#").isRaw)
        assertEquals(true, literal("true").booleanValue)

        val struct = expr("a::Point { x, y: 1, ..base }") as RattleStructLiteral
        assertEquals("a::Point", struct.path?.text)
        assertEquals(listOf("x", "y"), struct.fields.map { it.fieldName })
        assertEquals(listOf(true, false), struct.fields.map { it.isShorthand })
        assertTrue(struct.fields[0].expr is RattlePathExpr)
        assertEquals("1", struct.fields[1].expr?.text)
        assertEquals("base", struct.base?.text)
        assertEquals(struct, struct.fields[0].structLiteral)
        val rest = (expr("Point { x, .. } = p") as RattleBinaryExpr).left as RattleStructLiteral
        assertTrue(rest.hasRest)
        assertNull(rest.base)
        assertEquals(listOf("0", "1"), (expr("Pair { 0: a, 1: b }") as RattleStructLiteral).fields.map { it.fieldName })

        assertTrue((expr("()") as RattleTupleExpr).isUnit)
        assertEquals(listOf("a"), (expr("(a,)") as RattleTupleExpr).exprs.map { it.text })
        assertEquals("a", (expr("(a)") as RattleParenExpr).expr?.text)
        val list = expr("[a, b]") as RattleArrayExpr
        assertFalse(list.isRepeat)
        assertEquals(listOf("a", "b"), list.exprs.map { it.text })
        val repeat = expr("[0u8; N]") as RattleArrayExpr
        assertEquals("0u8" to "N", repeat.repeatValue?.text to repeat.repeatCount?.text)
    }

    fun testClosuresBlocksAndControlFlow() {
        val closure = expr("async move |a, b: u8| -> u8 requires { ⊤ } { a }") as RattleClosureExpr
        assertTrue(closure.isAsync && closure.isMove)
        assertEquals(listOf("a", "b"), closure.valueParams.map { it.pat?.text })
        assertEquals(listOf(null, "u8"), closure.valueParams.map { it.typeRef?.text })
        assertFalse(closure.valueParams[0].isFnParam)
        assertEquals("u8", closure.retType?.typeRef?.text)
        assertEquals(1, closure.contractClauses.size)
        assertTrue(closure.body is RattleBlockExpr)
        assertEquals("a + 1", (expr("|a| a + 1") as RattleClosureExpr).body?.text)
        assertTrue((expr("|| 1") as RattleClosureExpr).valueParams.isEmpty())

        val blocks = listOf("{ a }", "unsafe { a }", "const { a }", "async move { a }", "'l: { a }").map { expr(it) as RattleBlockExpr }
        assertEquals(listOf(false, true, false, false, false), blocks.map { it.isUnsafe })
        assertEquals(listOf(false, false, true, false, false), blocks.map { it.isConst })
        assertEquals(listOf(false, false, false, true, false), blocks.map { it.isAsync })
        assertEquals(listOf(null, null, null, null, "'l"), blocks.map { it.labelDecl?.name })
        assertTrue(blocks.all { it.block?.tailExpr?.text == "a" })

        val branches = expr("if a { 1 } else if let Some(x) = b && x { 2 } else { 3 }") as RattleIfExpr
        assertEquals("a" to "{ 1 }", branches.condition?.text to branches.thenBlock?.text)
        val second = branches.elseBranch!!.ifExpr!!
        val chain = second.condition as RattleBinaryExpr
        assertEquals("Some(x)" to "b", (chain.left as RattleLetExpr).let { it.pat?.text to it.expr?.text })
        assertEquals("{ 3 }", second.elseBranch?.block?.text)
        assertNull(second.elseBranch?.ifExpr)

        val match = expr("match a { #[cfg(x)] A | B if c => 1, _ => { 2 } }") as RattleMatchExpr
        assertEquals("a", match.scrutinee?.text)
        assertEquals(listOf("A | B", "_"), match.arms.map { it.pat?.text })
        assertEquals(listOf("c", null), match.arms.map { it.guard?.expr?.text })
        assertEquals(listOf("1", "{ 2 }"), match.arms.map { it.expr?.text })
        assertEquals("cfg", match.arms[0].attributes.single().name)

        val loop = expr("'outer: loop { break 'outer 1; }") as RattleLoopExpr
        assertEquals("'outer", loop.labelDecl?.name)
        val leave = loop.find<RattleBreakExpr>()
        assertEquals("'outer" to "1", leave.label?.referenceName to leave.expr?.text)
        val whileLoop = expr("while a < b { continue; }") as RattleWhileExpr
        assertEquals("a < b", whileLoop.condition?.text)
        assertNull(whileLoop.find<RattleContinueExpr>().label)
        val forLoop = expr("'f: for (i, x) in xs.iter() { }") as RattleForExpr
        assertEquals(Triple("(i, x)", "xs.iter()", "'f"), Triple(forLoop.pat?.text, forLoop.iterable?.text, forLoop.labelDecl?.name))
        val guarded = expr("do { a } finally { b }") as RattleDoFinallyExpr
        assertEquals("{ a }" to "{ b }", guarded.block?.text to guarded.finallyBlock?.text)
        assertNull((expr("return") as RattleReturnExpr).expr)
        assertEquals("a", (expr("return a") as RattleReturnExpr).expr?.text)
    }

    fun testStatementsAndTheValueOfABlock() {
        val block = parseValid("fn f() { let (a, b): (u8, u8) = c else { return }; a; if b { } ; ; b }").find<RattleBlock>()
        val let = block.statements[0] as RattleLetStmt
        assertEquals(listOf("a", "b"), let.bindings.map { it.name })
        assertEquals("(u8, u8)", let.typeRef?.text)
        assertEquals("c", let.initializer?.text)
        assertEquals("{ return }", let.elseBlock?.text)
        // the `;` after `if b { }` belongs to that statement; the one after it stands alone
        assertEquals(listOf(true, true, false), block.statements.filterIsInstance<RattleExprStmt>().map { it.hasSemicolon })
        assertTrue(block.statements[3] is RattleEmptyStmt)
        assertEquals("b", block.tailExpr?.text)

        fun tail(body: String) = parseValid("fn f() { $body }").find<RattleBlock>().tailExpr?.text
        assertNull(tail("a;"))
        assertNull(tail(""))
        assertNull(tail("let a = 1;"))
        assertNull(tail("a; fn g() {}"))
        assertEquals("if a { 1 } else { 2 }", tail("if a { 1 } else { 2 }"))
        assertEquals("m! { }", tail("m! { }"))

        val items = parseValid("fn f() { use a::b; struct S; fn g() {} let x = 1; }").find<RattleBlock>()
        assertEquals(3, items.items.size)
        assertEquals(listOf("S", "g"), items.namedItems.map { it.name })
    }

    fun testMacrosAttributesAndVisibility() {
        val file = parseValid(
            """
            #![no_std]
            #[derive(Clone, b::Copy)] #[path = "x"] #[cfg(test)] #[macro_derive(attributes(error, from))] #[unsafe(no_mangle)]
            struct S;
            #[macro_export] macro_rules! make { (${'$'}a:expr) => { ${'$'}a + [1] }; }
            make! { 1 }
            other::call!(a, (b));
            fn f() -> m!(T) { m![1]; m! { a } let m!(x) = m!(y); }
            """.trimIndent(),
        )
        assertEquals("no_std", file.innerAttributes.single().name)
        assertTrue(file.innerAttributes.single().isInner)
        val struct = file.items[0] as RattleStructItem
        assertEquals(listOf("derive", "path", "cfg", "macro_derive", "unsafe"), struct.attributes.map { it.name })
        assertEquals(listOf("Clone", "b::Copy"), struct.findAttribute("derive")!!.derivePaths.map { it.toString() })
        assertEquals("Copy", struct.findAttribute("derive")!!.derivePaths[1].name)
        assertEquals("b::Copy", struct.findAttribute("derive")!!.derivePaths[1].range.substring(file.text))
        assertEquals("x", struct.findAttribute("path")!!.stringValue)
        assertTrue(struct.findAttribute("cfg")!!.isCfgTest)
        assertEquals(listOf("error", "from"), struct.findAttribute("macro_derive")!!.macroDeriveAttributes)
        assertNull(struct.findAttribute("unsafe")!!.path)
        assertEquals(struct, struct.attributes[0].owner)
        assertTrue(struct.hasAttribute("cfg") && !struct.hasAttribute("test"))

        val definition = file.items[1] as RattleMacroDef
        assertEquals("make", definition.name)
        assertTrue(definition.isExported)
        assertEquals(2, definition.tokenTree!!.subtrees.size)
        assertEquals(listOf("$", "a", ":", "expr"), definition.tokenTree!!.subtrees[0].contentTokens().map { it.text }.toList())
        assertEquals(RattleTokenTypes.DOLLAR, definition.tokenTree!!.subtrees[0].contentTokens().first().node.elementType)
        assertEquals(" \$a + [1] ", definition.tokenTree!!.subtrees[1].contentText)

        val item = (file.items[2] as RattleMacroItem).macroCall!!
        assertEquals("make" to RattleMacroContext.ITEM, item.macroName to item.context)
        assertEquals(RattleTokenTypes.LBRACE, item.tokenTree?.openType)
        assertTrue(item.tokenTree!!.isClosed)
        val call = (file.items[3] as RattleMacroItem).macroCall!!
        assertEquals("other::call" to "call", call.path?.text to call.macroName)
        assertEquals("(b)", call.tokenTree!!.subtrees.single().text)

        val function = file.items[4] as RattleFnItem
        assertEquals(
            listOf(RattleMacroContext.TYPE, RattleMacroContext.STMT, RattleMacroContext.STMT, RattleMacroContext.PAT, RattleMacroContext.EXPR),
            function.findAll<RattleMacroCall>().map { it.context },
        )

        val prove = (expr("prove! { x ≤ 1 }") as RattleMacroExpr).macroCall!!
        assertTrue(prove.isProve)
        assertEquals("{ x ≤ 1 }", prove.contractBody?.text)
        assertNull(prove.tokenTree)

        val visibilities = parseValid("pub fn a() {} pub(crate) fn b() {} pub(super) fn c() {} pub(self) fn d() {} pub(in a::b) fn e() {} fn f() {}")
            .items.map { it.visibility }
        assertEquals(listOf(true, false, false, false, false, null), visibilities.map { it?.isPublic })
        assertEquals(listOf(false, true, false, false, false, null), visibilities.map { it?.isCrate })
        assertEquals(listOf(false, false, true, false, false, null), visibilities.map { it?.isSuper })
        assertEquals(listOf(false, false, false, true, false, null), visibilities.map { it?.isSelf })
        assertEquals("a::b", visibilities[4]!!.path?.text)
        assertTrue(visibilities[4]!!.hasIn)
    }

    fun testContractClauses() {
        val function = parseValid(
            "fn f() ghost limit: { ℕ } requires io { a } always { b } panics_only_if { c } total_if { d } spec { e } canceled { g } {}",
        ).items.single() as RattleFnItem
        val clauses = function.contractClauses
        assertEquals(listOf("ghost", "requires", "always", "panics_only_if", "total_if", "spec", "canceled"), clauses.map { it.clauseKind })
        assertEquals(listOf("limit", "io", null, null, null, null, null), clauses.map { it.labelIdentifier?.text })
        assertEquals(listOf(true, false, false, false, false, false, false), clauses.map { it.isGhostParam })
        assertEquals("{ ℕ }", clauses[0].contractBody?.text)
        assertEquals(" ℕ ", clauses[0].contractBody!!.innerRange().substring(clauses[0].contractBody!!.text))
        assertTrue(clauses.all { it.contractBody!!.isValidHost })

        val async = expr("async ensures { ⊤ } { 1 }") as RattleBlockExpr
        assertEquals("ensures", async.contractClauses.single().clauseKind)
        assertEquals(async, async.contractClauses.single().contractBody?.owner)
    }
}
