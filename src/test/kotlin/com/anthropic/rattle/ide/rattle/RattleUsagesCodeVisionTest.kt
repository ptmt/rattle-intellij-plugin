package com.anthropic.rattle.ide.rattle

import com.anthropic.rattle.ide.rattle.codevision.RattleUsagesCodeVisionProvider
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.anthropic.rattle.ide.rattle.psi.RattleStructItem
import com.intellij.codeInsight.codeVision.settings.PlatformCodeVisionIds
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.utils.codeVision.CodeVisionTestCase

class RattleUsagesCodeVisionTest : CodeVisionTestCase() {

    fun testUsageHintsAboveTypesFunctionsAndMethods() {
        myFixture.addFileToProject(
            "consumer.rt",
            """
            fn consume(b: Buffer) -> Outcome {
                helper(b)
            }
            """.trimIndent(),
        )
        // No hint on `Unused`, `main` and `accept`, which have no usages. None on the `len` of `Queue` either:
        // `b.len()` is the one of `Buffer`, and `make().len()` could be any of the two, so it counts for neither.
        testProviders(
            """
            pub struct Buffer {/*<# [8 usages] #>*/
                len: usize,
            }

            pub enum Outcome {/*<# [3 usages] #>*/
                Done,
                Failed(Buffer),
            }

            pub trait Sink {/*<# [1 usage] #>*/
                fn accept(&self, b: Buffer);
            }

            struct Unused;

            pub const LIMIT: usize = 4096;/*<# [1 usage] #>*/

            pub fn helper<S: Sink>(b: Buffer) -> Outcome {/*<# [2 usages] #>*/
                let limit = LIMIT;
                Outcome::Done
            }

            impl Buffer {
                pub fn new() -> Buffer {/*<# [1 usage] #>*/
                    Buffer { len: 0 }
                }

                pub fn len(&self) -> usize {/*<# [1 usage] #>*/
                    self.len
                }
            }

            struct Queue;/*<# [1 usage] #>*/

            impl Queue {
                fn len(&self) -> usize {
                    0
                }
            }

            fn main() {
                let b = Buffer::new();
                b.len();
                make().len();
                helper(b);
            }
            """.trimIndent(),
            "main.rt",
            PlatformCodeVisionIds.USAGES.key,
        )
    }

    fun testCountIsALowerBoundWhenTheNameIsInTooManyFiles() {
        for (i in 1..120) {
            myFixture.addFileToProject("user$i.rt", "fn user$i() { shared(); }")
        }
        val file = myFixture.configureByText("lib.rt", "pub fn shared() {}")
        val shared = PsiTreeUtil.findChildOfType(file, RattleFnItem::class.java)!!

        val usages = RattleUsagesCodeVisionProvider.countUsages(shared)!!
        assertEquals(100, usages.count)
        assertTrue(usages.isLowerBound)
        assertEquals("100+ usages", RattleUsagesCodeVisionProvider().getHint(shared, file))
    }

    fun testNoHintWhenTheNameIsInTooManyFilesButRarelyReferenced() {
        for (i in 1..120) {
            myFixture.addFileToProject("local$i.rt", "fn local$i() { let config = 1; }")
        }
        val file = myFixture.configureByText("lib.rt", "pub struct config;")
        val config = PsiTreeUtil.findChildOfType(file, RattleStructItem::class.java)!!

        assertNull(RattleUsagesCodeVisionProvider.countUsages(config))
        assertNull(RattleUsagesCodeVisionProvider().getHint(config, file))
    }
}
