package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.resolve.RattleScopes
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** The lexical scopes: which declarations code at a place sees, and which one a name means. */
class RattleScopesTest : BasePlatformTestCase() {
    /** The names that are seen at `<caret>`, the nearest first. */
    private fun namesAt(code: String): List<String> {
        myFixture.configureByText("scopes.rt", code.trimIndent())
        val place = myFixture.file.findElementAt(myFixture.caretOffset)!!
        val names = ArrayList<String>()
        RattleScopes.processDeclarations(place) { name, _ ->
            names += name
            true
        }
        return names
    }

    /** What the path with this text resolves to, as `kind name@line`; the first such path of the file. */
    private fun target(code: String, pathText: String, occurrence: Int = 0): String? {
        val file = myFixture.configureByText("scopes.rt", code.trimIndent())
        val path = PsiTreeUtil.findChildrenOfType(file, RattlePath::class.java).filter { it.text == pathText }[occurrence]
        return describe(path.reference?.resolve())
    }

    private fun describe(element: PsiElement?): String? {
        if (element == null) return null
        val document = myFixture.getDocument(element.containingFile)
        val named = element as RattleNamedElement
        return "${named.kindLabel()} ${named.name}@${document.getLineNumber(named.textOffset) + 1}"
    }

    fun testALetBindsAfterItsStatementAndTheNearestOneWins() {
        val code = """
            fn f(x: u8) {
                let y = x;
                let x = x + y;
                let z = x;
                let later = 0;
            }
        """
        // the value of `let x` sees the parameter; the statement after it sees the new `x`
        assertEquals("parameter x@1", target(code, "x", 0))
        assertEquals("parameter x@1", target(code, "x", 1))
        assertEquals("variable y@2", target(code, "y"))
        assertEquals("variable x@3", target(code, "x", 2))
        assertEquals(listOf("y", "x"), namesAt("fn f(x: u8) { let y = 1; let z = <caret>y; let later = 2; }"))
    }

    fun testALetElseDoesNotBindInItsElseBlock() {
        val code = """
            fn f(found: Option<u8>) -> u8 {
                let inner = 0;
                let Some(inner) = found else { return inner };
                inner
            }
        """
        assertEquals("variable inner@2", target(code, "inner", 0))
        assertEquals("variable inner@3", target(code, "inner", 1))
    }

    fun testIfLetAndWhileLetBindInTheBlockAndInLaterConditionsOfTheChain() {
        val code = """
            fn f(a: Option<u8>) -> u8 {
                let x = 0;
                if let Some(x) = a && x > 1 && let Some(y) = get(x) {
                    x + y
                } else {
                    x
                }
            }
        """
        assertEquals("variable x@3", target(code, "x", 0)) // `x > 1`
        assertEquals("variable x@3", target(code, "x", 1)) // `get(x)`
        assertEquals("variable x@3", target(code, "x", 2)) // the block
        assertEquals("variable y@3", target(code, "y"))
        assertEquals("variable x@2", target(code, "x", 3)) // the `else` branch sees the outer one
        // the function itself is an item of the module, which is not a lexical scope
        assertEquals(listOf("item", "it"), namesAt("fn f(it: I) { while let Some(item) = it.next() { <caret> } }"))
        // the value of an `if let` does not see what its pattern binds
        assertEquals(listOf("a"), namesAt("fn f(a: A) { if let Some(x) = <caret>a { } }"))
    }

    fun testAMatchArmBindsInItsGuardAndItsValue() {
        val code = """
            fn f(a: Option<u8>, n: u8) -> u8 {
                match a {
                    Some(n) if n > 0 => n,
                    Some(m) if let Some(k) = half(m) => k + m,
                    other => n,
                }
            }
        """
        assertEquals("variable n@3", target(code, "n", 0)) // the guard
        assertEquals("variable n@3", target(code, "n", 1)) // the value
        assertEquals("variable k@4", target(code, "k"))
        assertEquals("variable m@4", target(code, "m", 1))
        assertEquals("parameter n@1", target(code, "n", 2)) // another arm
    }

    fun testAForLoopBindsInItsBlockOnly() {
        assertEquals(listOf("item", "items"), namesAt("fn f(items: V) { for item in items { <caret> } }"))
        assertEquals(listOf("items"), namesAt("fn f(items: V) { for item in <caret>items { } }"))
    }

    fun testAClosureBindsItsParametersAndSeesTheLocalsAroundIt() {
        val code = """
            fn f(count: u8) -> u8 {
                let total = count;
                let double = |count: u8, (a, b): (u8, u8)| count * 2 + a + b + total;
                double(count, (1, 2))
            }
        """
        assertEquals("variable count@3", target(code, "count", 1))
        assertEquals("variable a@3", target(code, "a"))
        assertEquals("variable total@2", target(code, "total"))
        assertEquals("parameter count@1", target(code, "count", 2))
    }

    fun testAFunctionBindsItsParametersInItsClausesAndBody() {
        myFixture.configureByText(
            "scopes.rt",
            """
            impl Buffer {
                fn push(&mut self, byte: u8) -> usize
                    requires { byte ≤ 100 }
                {
                    self.len + byte
                }
            }
            """.trimIndent(),
        )
        val function = PsiTreeUtil.findChildOfType(myFixture.file, RattleFnItem::class.java)!!
        val clause = function.contractClauses.single().contractBody!!
        assertTrue(RattleScopes.resolve(clause, "byte") is RattlePatBinding)
        assertTrue(RattleScopes.resolve(clause, "self") is RattleSelfParam)
        val self = PsiTreeUtil.findChildrenOfType(function.block, RattlePath::class.java).first { it.text == "self" }
        assertEquals(function.selfParam, self.reference?.resolve())
        // the type of a parameter does not see the parameters
        assertNull(RattleScopes.resolve(function.valueParams.single().typeRef!!, "byte"))
    }

    fun testANestedFunctionSeesTheItemsAroundItButNotTheLocals() {
        val names = namesAt(
            """
            fn outer<T>(param: T) {
                let local = 1;
                fn nested<U>(inner: U) {
                    <caret>
                }
                struct Helper;
                use a::b::imported;
            }
            """,
        )
        assertEquals(listOf("inner", "U", "nested", "Helper", "imported"), names)
    }

    fun testGenericParametersAreSeenInAllOfTheirItem() {
        val code = """
            struct Pair<'a, T, const N: usize> { first: &'a T, rest: [T; N] }
            impl<T: Into<U>, U> Pair<'static, T, 2> {
                fn get<V, level l>(&self, value: V) -> T where V: Into<T> { value.into() }
            }
        """
        assertEquals("type parameter T@1", target(code, "T", 0))
        assertEquals("const parameter N@1", target(code, "N"))
        assertEquals("type parameter U@2", target(code, "U"))      // in the bound of the parameter before it
        assertEquals("type parameter T@2", target(code, "T", 2))  // the `impl` has its own `T`
        assertEquals("type parameter T@2", target(code, "T", 3))  // seen in the method
        assertEquals("type parameter V@3", target(code, "V", 0))
        assertEquals(
            listOf("V", "l", "T", "U"),
            namesAt("impl<T, U> P<T> { fn get<V, level l>() { <caret> } }"),
        )
        // a lifetime is found from where it is used, also one of a `for<..>`
        val file = myFixture.configureByText("scopes.rt", "fn f<'a>(x: &'a u8, g: for<'b> fn(&'b u8), h: &'static u8) {}")
        val lifetimes = PsiTreeUtil.findChildrenOfType(file, RattleLifetime::class.java).toList()
        assertEquals(listOf("lifetime 'a@1", "lifetime 'b@1", null), lifetimes.map { describe(it.reference?.resolve()) })
        assertTrue(lifetimes[1].reference!!.resolve()!!.parent is RattleForLifetimes)
    }

    fun testItemsAndImportsOfABlockAreSeenBeforeTheirPlace() {
        val code = """
            fn f() -> u8 {
                let value = helper();
                fn helper() -> u8 { LIMIT }
                const LIMIT: u8 = 1;
                value
            }
        """
        assertEquals("function helper@3", target(code, "helper"))
        assertEquals("const LIMIT@4", target(code, "LIMIT"))
    }

    fun testALabelIsSeenInItsLoopUpToAClosure() {
        val file = myFixture.configureByText(
            "scopes.rt",
            """
            fn f() {
                'outer: loop {
                    'inner: for x in xs {
                        if x { break 'outer; }
                        continue 'inner;
                    }
                    let g = || { break 'outer; };
                    'outer: { break 'outer; }
                }
            }
            """.trimIndent(),
        )
        val labels = PsiTreeUtil.findChildrenOfType(file, RattleLabel::class.java).map { describe(it.reference?.resolve()) }
        assertEquals(listOf("label 'outer@2", "label 'inner@3", null, "label 'outer@8"), labels)
        // a label is no value: a path never means one
        assertNull(RattleScopes.resolve(PsiTreeUtil.findChildOfType(file, RattleLabel::class.java)!!, "outer"))
    }

    fun testEachAlternativeOfAnOrPatternBindsAndTheFirstIsTheDeclaration() {
        val code = """
            fn f(a: Shape) -> u8 {
                match a {
                    Shape::Square(side) | Shape::Circle(side) => side,
                }
            }
        """
        assertEquals("variable side@3", target(code, "side"))
        val bindings = PsiTreeUtil.findChildrenOfType(myFixture.file, RattlePatBinding::class.java).filter { it.name == "side" }
        assertEquals(2, bindings.size)
    }

    fun testANameOfAConstantInAPatternIsNoBinding() {
        val file = myFixture.configureByText(
            "scopes.rt",
            """
            use Kind::*;
            const LIMIT: u8 = 4;
            struct Marker;
            enum Kind { Plain, Pair(u8, u8) }
            fn f(n: u8, k: Kind) -> u8 {
                match n {
                    LIMIT => 0,
                    other => other,
                }
                match k {
                    Plain => 1,
                    Pair => 2,
                    None => 3,
                }
            }
            """.trimIndent(),
        )
        val bindings = PsiTreeUtil.findChildrenOfType(file, RattlePatBinding::class.java).associateBy { it.name }
        // a constant of the file and a unit variant that a `use` brings are compared with, not bound
        assertTrue(bindings["LIMIT"]!!.isConstantLike)
        assertEquals("const LIMIT@2", describe(bindings["LIMIT"]!!.reference?.resolve()))
        assertEquals("variant Plain@4", describe(bindings["Plain"]!!.reference?.resolve()))
        // a variant with a payload, and a name that the file does not declare, stay bindings for now
        assertFalse(bindings["Pair"]!!.isConstantLike)
        assertFalse(bindings["None"]!!.isConstantLike)
        assertFalse(bindings["other"]!!.isConstantLike)
        assertNull(bindings["other"]!!.reference)

        val arm = PsiTreeUtil.findChildrenOfType(file, RattleMatchArm::class.java).first()
        assertNull(RattleScopes.resolve(arm.expr!!, "LIMIT") { it is RattlePatBinding })
        assertEquals("variable other@8", target(file.text, "other"))
    }

    fun testAModuleSeesNothingOfTheCodeAroundIt() {
        val names = namesAt(
            """
            fn outer<T>(param: T) {
                struct Helper;
                mod inner {
                    fn f() { let own = 1; <caret> }
                }
            }
            """,
        )
        assertEquals(listOf("own"), names)
    }
}
