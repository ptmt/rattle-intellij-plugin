package com.anthropic.rattle.ide.rattle.types.psi

/** Shapes of declarations that a body leans on: aliases, const parameters, opaque results, local items, families. */
class RattleInferenceShapesTest : RattleInferenceTestCase() {
    fun testAliasesConstParametersAndOpaqueResults() {
        check(
            """
            type Bytes = Vec<u8>;
            type Pair<T> = (T, T);
            struct Grid<const W: usize, const H: usize> { cells: [[u8; W]; H] }
            fn make<const N: usize>() -> [u8; N] { [0; N] }
            fn evens() -> impl Iterator<Item = u8> { (0..10u8).filter(|n| *n % 2 == 0) }
            fn shown(value: impl Clone + Default) -> impl Clone { value }
            enum Shape { Circle(u8), Square { side: u8 } }
            impl Shape {
                fn unit() -> Self { Self::Circle(1) }
                fn side(&self) -> u8 {
                    match self { Self::Circle(radius/*: &u8*/) => *radius, Self::Square { side } => *side }
                }
            }

            fn shapes(grid: Grid<3, 2>) {
                let a/*: Vec<u8>*/ = Bytes::new();
                let b: Pair<bool> = (true, false);
                let c/*: bool*/ = b.0;
                let d/*: [u8; 3]*/ = make::<3>();
                let e: [u8; 2] = make()/*: [u8; 2]*/;
                let f/*: [[u8; 3]; 2]*/ = grid.cells;
                let g/*: u8*/ = grid.cells[0][1];
                for n/*: u8*/ in evens() {}
                let h/*: Vec<u8>*/ = evens().collect::<Vec<u8>>();
                let i/*: impl Clone*/ = shown(1u8);
                let j/*: Shape*/ = Shape::unit();
                let k/*: u8*/ = j.side();
            }
            """
        )
    }

    fun testItemsThatABodyDeclares() {
        check(
            """
            fn outer() -> u8 {
                fn inner(n: u8) -> u8 { n/*: u8*/ }
                const LOCAL: u8 = 3;
                struct Local { value: u8 }
                impl Local { fn get(&self) -> u8 { self.value/*: u8*/ } }
                trait Doubled { fn doubled(&self) -> u16; }
                impl Doubled for Local { fn doubled(&self) -> u16 { 2 } }
                let a/*: u8*/ = inner(LOCAL);
                let b/*: Local*/ = Local { value: a };
                let c/*: u8*/ = b.value/*=> Local.value*/;
                let d/*: u8*/ = b.get/*=> Local::get*/();
                let e/*: u16*/ = b.doubled/*=> <Local as Doubled>::doubled | Doubled::doubled*/();
                c
            }
            """
        )
    }

    fun testDerivedImplsAndImplsThroughARenamedTrait() {
        val file = check(
            """
            trait Shape { fn area(&self) -> u32; }
            mod shapes {
                use super::Shape as Area;
                pub struct Square(pub u32);
                impl Area for Square { fn area(&self) -> u32 { self.0 } }
            }
            #[derive(Clone, PartialEq)]
            struct Wrapper<T> { value: T }
            struct Opaque;

            fn derived(square: shapes::Square, wrapper: Wrapper<u8>, opaque: Wrapper<Opaque>) {
                let a/*: u32*/ = square.area/*=> <Square as Area>::area | Shape::area*/();
                let b/*: Wrapper<u8>*/ = wrapper.clone();
                // The impl that the derive writes asks `Clone` of the parameter.
                let c/*: {unknown}*/ = opaque.clone();
                let d/*: bool*/ = wrapper == b;
            }
            """
        )
        // The impls are those that the derive expands to, one for each trait, and none is made up beside them.
        val names = rattleNameResolution(project)
        val written = names.implsOf(names.crateOf(file)!!).filter { !it.containingFile.isPhysical }
        assertEquals(listOf("Clone", "PartialEq"), written.mapNotNull { it.traitRef?.referenceName })
        val wrapper = AdtPsiDef(find(file, com.anthropic.rattle.ide.rattle.psi.RattleStructItem::class.java) { it.name == "Wrapper" })
        val view = RattlePsiDatabase.getInstance(project).viewFor(file)
        val clone = view.langItem(com.anthropic.rattle.ide.rattle.types.LangItem.CLONE) as com.anthropic.rattle.ide.rattle.types.TraitDef
        val impls = view.implsOfTrait(clone, com.anthropic.rattle.ide.rattle.types.TyFingerprint.Adt(wrapper))
        assertEquals(listOf(written[0]), impls.filter { it !is DerivedImplDef }.filter { (it.psi as? com.anthropic.rattle.ide.rattle.psi.RattleImplItem)?.typeRef?.text?.startsWith("Wrapper") == true }.map { it.psi })
        assertTrue(impls.none { it is DerivedImplDef })
    }

    /** `library/core/src/num.rt`: `MaybeNan<f32>` and `MaybeNan<f64>` each have a `new`, and a trait has a level. */
    fun testArgumentsChooseAmongImplsForOneHeadAndLevelsAreNoTypes() {
        check(
            """
            struct Wide<T>(T);
            impl Wide<f32> { fn new(value: f32) -> Wide<f32> { Wide(value) } fn bits(self) -> u32 { 0 } }
            impl Wide<f64> { fn new(value: f64) -> Wide<f64> { Wide(value) } fn bits(self) -> u64 { 0 } }
            trait Run<level m, Arguments> { type Output; fn run(&self, arguments: Arguments) -> Self::Output; }
            struct Twice<F>(F);
            impl<level m, Arguments, R, F: Run<m, Arguments, Output = R>> Run<m, Arguments> for Twice<F> {
                type Output = R;
                fn run(&self, arguments: Arguments) -> R { self.0.run/*=> Run::run*/(arguments)/*: R*/ }
            }
            struct Length;
            impl<level m> Run<m, &str> for Length { type Output = usize; fn run(&self, text: &str) -> usize { text.len() } }

            fn chosen(narrow: f32, wide: f64) {
                let a/*: Wide<f32>*/ = Wide::new/*=> Wide<f32>::new*/(narrow);
                let b/*: u64*/ = Wide::new/*=> Wide<f64>::new*/(wide).bits();
                let c/*: usize*/ = Twice(Length).run("text");
            }
            """
        )
    }

    fun testFamiliesAndTheirArguments() {
        check(
            """
            trait Lending { type Lent<'a>; fn lend<'a>(&'a self) -> Self::Lent<'a>; }
            struct Words(String);
            impl Lending for Words { type Lent<'a> = &'a str; fn lend<'a>(&'a self) -> &'a str { self.0.as_str() } }
            trait Container { type Of<T>; fn wrap<T>(value: T) -> Self::Of<T>; }
            struct Options;
            impl Container for Options { type Of<T> = Option<T>; fn wrap<T>(value: T) -> Option<T> { Some(value) } }

            fn families<L: Lending, C: Container>(words: Words, lender: &L) {
                let a/*: &str*/ = words.lend();
                let b/*: L::Lent*/ = lender.lend();
                let c/*: Option<u8>*/ = Options::wrap(1u8);
                let d/*: C::Of<bool>*/ = C::wrap(true);
                let e/*: Option<char>*/ = <Options as Container>::wrap('x');
            }
            """
        )
    }

    fun testLoopsOverWhatAMethodGives() {
        check(
            """
            struct Counter { count: u8 }
            impl Iterator for Counter { type Item = u8; fn next(&mut self) -> Option<u8> { None } fn size_hint(&self) -> (usize, Option<usize>) { (0, None) } fn count(self) -> usize { 0 } fn last(self) -> Option<u8> { None } }
            fn loops(mut counter: Counter, pairs: Vec<(u8, String)>) {
                while let Some(n/*: u8*/) = counter.next() {}
                for (number/*: &u8*/, text/*: &String*/) in &pairs {}
                for (number/*: u8*/, text/*: String*/) in pairs {}
                let doubled/*: Option<u8>*/ = counter.by_ref().map(|n/*: u8*/| n * 2).next();
                let total/*: u8*/ = counter.fold(0, |sum/*: u8*/, n| sum + n);
            }
            """
        )
    }

    fun testExternTypesDefaultArgsInExpressionPathsAndNamedImplSelfFallback() {
        check(
            """
            unsafe extern "Rust" {
                pub type Handle;
                pub safe fn open() -> Handle;
                pub safe fn size(h: &Handle) -> usize;
            }
            struct Wrapper { raw: Handle }

            enum Plain {}
            enum Leveled {}
            struct Lock<T, L = Plain> { value: T }
            impl<T> Lock<T> { fn new(value: T) -> Lock<T> { Lock { value } } }
            impl<T> Lock<T, Leveled> { fn with_level(value: T) -> Lock<T, Leveled> { Lock { value } } }

            trait Compare { fn cmp(&self, other: &Self) -> bool; }
            trait PartialCompare { fn partial_cmp(&self, other: &Self) -> Option<bool>; }
            struct Key(u8);
            impl Compare for Key as ByValue { fn cmp(&self, other: &Self) -> bool { self.0 == other.0 } }
            impl PartialCompare for Key as ByValue {
                fn partial_cmp(&self, other: &Self) -> Option<bool> {
                    Some(Self::cmp(self, other)/*: bool*/)
                }
            }

            fn check_all(w: &Wrapper) {
                let h/*: Handle*/ = open();
                let n/*: usize*/ = size(&w.raw/*: Handle*/);
                let plain/*: Lock<u8>*/ = Lock::new/*=> Lock<T>::new*/(1u8);
                let leveled/*: Lock<u8, Leveled>*/ = Lock::with_level/*=> Lock<T, Leveled>::with_level*/(2u8);
            }
            """
        )
    }
}
