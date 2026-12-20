package com.anthropic.rattle.ide.rattle.types.psi

/** Literals, locals, patterns, constructors, control flow: what a body is made of before any trait is asked. */
class RattleInferenceBasicsTest : RattleInferenceTestCase() {
    fun testLiteralsAndTheirDefaults() {
        check(
            """
            fn main() {
                let a/*: i32*/ = 1;
                let b/*: u8*/ = 2u8;
                let c/*: f64*/ = 1.5;
                let d/*: f32*/ = 1.5f32;
                let e/*: bool*/ = true;
                let f/*: char*/ = 'c';
                let g/*: &str*/ = "text";
                let h/*: ()*/ = ();
                let i/*: u8*/ = b'a';
                let j/*: &[u8; 5]*/ = b"a\n\x41\\c";
                let raw/*: &[u8; 4]*/ = br#"a\"b"#;
                let k: u64 = 7/*: u64*/;
                let l/*: i64*/ = -5i64;
                let m: i8 = -5/*: i8*/;
                let n/*: usize*/ = 0usize;
                let o/*: f32*/ = 2f32;
                let p/*: (i32, bool, char, f64)*/ = (a, true, 'c', 1.5);
                let q/*: [i32; 3]*/ = [1, 2, 3];
                let r/*: [u8; 4]*/ = [0u8; 4];
                let s/*: u16*/ = 300 as u16;
                let t/*: i64*/ = b as i64;
            }
            """
        )
    }

    fun testALiteralTakesTheTypeThatItMeetsLater() {
        check(
            """
            fn takes(wide: u64, small: i8) {}
            fn main() {
                let wide/*: u64*/ = 1;
                let small/*: i8*/ = 2;
                takes(wide, small);
                let sum/*: u16*/ = 1 + 2u16;
                let mut total/*: usize*/ = 0;
                total += "abc".len();
                let mut list/*: Vec<u32>*/ = Vec::new();
                list.push(7/*: u32*/);
                let first: u32 = list[0];
                let unused/*: i32*/ = 300;
                let half/*: f32*/ = 0.5;
                let float: f32 = half * 2.0/*: f32*/;
            }
            """
        )
    }

    fun testPatternsBindByValueAndThroughReferences() {
        check(
            """
            struct Point { x: u8, y: u64 }
            struct Pair(u8, bool);
            enum Shape { Empty, Circle(u8), Square { side: u16 } }

            fn patterns(point: Point, pair: Pair, lent: &Point, shape: &Shape, tuple: (u8, (bool, char)), mut changed: Point, unique: &mut Pair) {
                let Point { x/*: u8*/, y/*: u64*/ } = point;
                let Pair(first/*: u8*/, second/*: bool*/) = pair;
                let Point { x: a/*: &u8*/, y: ref b/*: &u64*/ } = lent;
                let (n/*: u8*/, (flag/*: bool*/, letter/*: char*/)) = tuple;
                let &Point { x: c/*: u8*/, .. } = lent;
                let ref r/*: &Point*/ = changed;
                let ref mut m/*: &mut Point*/ = changed;
                let Point { x: ref mut q/*: &mut u8*/, .. } = changed;
                let Pair(u/*: &mut u8*/, ref v/*: &bool*/) = unique;
                let whole/*: &Shape*/ = shape;
                match shape {
                    Shape::Circle(radius/*: &u8*/) => {}
                    Shape::Square { side/*: &u16*/ } => {}
                    empty/*: &Shape*/ @ Shape::Empty => {}
                }
                match *shape {
                    Shape::Circle(radius/*: u8*/) => {}
                    _ => {}
                }
                if let Shape::Square { side: s/*: &u16*/ } = shape {}
                let Shape::Circle(known/*: &u8*/) = shape else { return };
            }

            fn options(maybe: Option<(u8, char)>, lent: &Option<Point>, nested: Option<Option<bool>>, result: Result<u16, &str>) {
                if let Some((number/*: u8*/, letter/*: char*/)) = maybe {}
                if let Some(point/*: &Point*/) = lent {}
                if let Some(Point { x/*: &u8*/, .. }) = lent {}
                while let Some(Some(flag/*: bool*/)) = nested {}
                match result {
                    Ok(value/*: u16*/) if value > 1 => {}
                    Ok(0 | 1) => {}
                    Ok(other/*: u16*/) => {}
                    Err(text/*: &str*/) => {}
                }
                let both/*: (u8, char)*/ = match maybe { Some(pair) => pair, None => (0, 'a') };
            }

            fn slices(bytes: &[u8], array: [bool; 3], owned: &mut [char]) {
                if let [head/*: &u8*/, rest/*: &[u8]*/ @ .., last/*: &u8*/] = bytes {}
                let [a/*: bool*/, b, c] = array;
                if let [first/*: &mut char*/, ..] = owned {}
            }
            """
        )
    }

    fun testConstructorsOfStructsAndEnums() {
        check(
            """
            struct Point { x: u8, y: u64 }
            struct Wrapper<T>(T);
            struct Unit;
            enum Tree<T> { Leaf(T), Node { left: Box<Tree<T>>, right: Box<Tree<T>> }, Nil }

            impl Point {
                const ORIGIN: Point = Point { x: 0, y: 0 };
                const LIMIT: u8 = 9;
                fn new(x: u8) -> Self { Self { x, y: 0 } }
                fn limit() -> u8 { Self::LIMIT/*: u8*/ }
                fn moved(self) -> Self { Self { x: self.x/*: u8*/ + 1, ..self } }
                fn origin() -> Self { Self::ORIGIN/*: Point*/ }
                fn again(&self) -> Point { Self::new/*=> Point::new*/(self.x) }
            }

            impl<T> Wrapper<T> {
                fn wrap(value: T) -> Self { Self(value)/*: Wrapper<T>*/ }
                fn get(&self) -> &T { &self.0/*: T*/ }
            }

            fn constructors() {
                let p/*: Point*/ = Point { x: 1, y/*=> Point.y*/: 2 };
                let o/*: Point*/ = Point::ORIGIN/*=> Point::ORIGIN*/;
                let q/*: Point*/ = Point::new/*=> Point::new*/(3);
                let w/*: Wrapper<bool>*/ = Wrapper(true);
                let u/*: Unit*/ = Unit;
                let leaf/*: Tree<u8>*/ = Tree::Leaf(1u8);
                let nil/*: Tree<char>*/ = Tree::<char>::Nil;
                let node/*: Tree<u8>*/ = Tree::Node { left: Box::new(leaf), right: Box::new(Tree::Nil) };
                let some/*: Option<i32>*/ = Some(1);
                let none: Option<u16> = None/*: Option<u16>*/;
                let ok: Result<u8, bool> = Ok(1)/*: Result<u8, bool>*/;
                let x/*: u64*/ = p.y/*=> Point.y*/;
                let inner/*: bool*/ = w.0;
                let wrapped/*: Wrapper<&str>*/ = Wrapper::wrap("text");
                let got/*: &&str*/ = wrapped.get();
                let mapped/*: Option<Wrapper<u8>>*/ = Some(1u8).map(Wrapper);
            }
            """
        )
    }

    fun testBlocksBranchesAndLoops() {
        check(
            """
            fn control(flag: bool, count: u8, maybe: Option<u16>) -> u16 {
                let a/*: u8*/ = if flag { 1 } else { count };
                let b/*: ()*/ = if flag { };
                let c/*: u16*/ = match maybe { Some(n) => n, None => return 0 };
                let d/*: &str*/ = { let inner = 1; "text" };
                let e/*: Option<u8>*/ = loop { break Some(1u8); };
                let f/*: u8*/ = 'outer: loop { loop { break 'outer 3u8; } };
                let g/*: ()*/ = while flag { break; };
                let h/*: i32*/ = 'block: { if flag { break 'block 1; } 2 };
                let i/*: u16*/ = if let Some(n) = maybe { n } else if flag { 7 } else { c };
                let j/*: bool*/ = match count { 0 => true, 1..=9 => false, _ => flag };
                let k/*: u8*/ = unsafe { count };
                let l/*: !*/ = return c;
            }

            fn never(flag: bool) -> u8 {
                let a/*: u8*/ = if flag { 1u8 } else { panic!() };
                let b/*: u8*/ = match flag { true => todo!(), false => 2u8 };
                let c/*: !*/ = loop {};
            }
            """
        )
    }

    fun testConstantsStaticsAndArrayLengths() {
        check(
            """
            const LIMIT: usize = 4;
            const NAMES: [&str; 2] = ["a", "b"/*: &str*/];
            const DOUBLE: usize = LIMIT * 2/*: usize*/;
            static mut COUNTER: u32 = 0;
            static GREETING: &str = "hello";
            struct Buffer { bytes: [u8; LIMIT + 1/*: usize*/] }
            enum Level { Low = 1, High = 10 }

            fn constants() {
                let a/*: usize*/ = LIMIT;
                let b/*: &str*/ = NAMES[0];
                let c/*: u32*/ = unsafe { COUNTER };
                let d/*: usize*/ = GREETING.len();
                let e/*: [u8; 4]*/ = [0u8; LIMIT];
                let g/*: [i32; 8]*/ = [0; DOUBLE];
                let buffer = Buffer { bytes: [0; 5] };
                let h/*: [u8; 5]*/ = buffer.bytes;
                let f/*: [bool; 2]*/ = [true; 2];
            }
            """
        )
    }
}
