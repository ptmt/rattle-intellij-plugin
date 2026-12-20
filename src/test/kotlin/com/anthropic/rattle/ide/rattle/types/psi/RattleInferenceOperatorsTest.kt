package com.anthropic.rattle.ide.rattle.types.psi

/** Operators, autoderef and autoref, the wide references, `?`, `await` and `for`. */
class RattleInferenceOperatorsTest : RattleInferenceTestCase() {
    fun testOperatorsOfTraitsAndOfTheLanguage() {
        check(
            """
            use core::{Add, AddAssign, Index, Mul, Neg};

            #[derive(Clone, Copy)]
            struct Meters(i32);
            impl Add for Meters { type Output = Meters; fn add(self, other: Meters) -> Meters { Meters(self.0 + other.0) } }
            impl Mul<i32> for Meters { type Output = Meters; fn mul(self, factor: i32) -> Meters { Meters(self.0 * factor) } }
            impl Mul<u8> for Meters { type Output = (); fn mul(self, _: u8) {} }
            impl Neg for Meters { type Output = Meters; fn neg(self) -> Meters { Meters(-self.0) } }
            impl Index<usize> for Meters { type Output = i32; fn index(&self, _: usize) -> &i32 { &self.0 } }
            impl AddAssign for Meters { fn add_assign(&mut self, other: Meters) { self.0 += other.0; } }
            impl PartialEq for Meters {}

            fn operators(a: Meters, b: Meters, flag: bool, x: u8, y: u8, f: f64) {
                let sum/*: Meters*/ = a + b;
                let scaled/*: Meters*/ = sum * 2i32;
                let negated/*: Meters*/ = -scaled;
                let part/*: i32*/ = negated[0];
                let same/*: bool*/ = a == b;
                let builtin/*: u8*/ = x * y + 1;
                let shifted/*: u8*/ = x << 3u32;
                let compare/*: bool*/ = x < y && !flag;
                let not/*: u8*/ = !x;
                let float/*: f64*/ = f * 2.0 - 1.0;
                let mut total = a;
                total += b;
                let mut count/*: u8*/ = 0;
                count += x;
                let lent/*: &i32*/ = &negated[0];
                let range/*: Range<u8>*/ = x..y;
                let from/*: RangeFrom<usize>*/ = 1usize..;
                let full/*: RangeFull*/ = ..;
                let inclusive/*: RangeInclusive<i32>*/ = 1..=2;
                let negative/*: i32*/ = -1;
                let remainder/*: u8*/ = x % 3;
                let bits/*: u8*/ = x & y | 1 ^ x;
                let unit/*: ()*/ = { count = 1 };
            }

            // Neither product has a type until the numbers get their default (`tests/language/inference`).
            fn late_operands() {
                let area: Meters = Meters(2) * 3 * 4;
                let chosen/*: Meters*/ = Meters(2) * 3;
            }
            """
        )
    }

    fun testReceiversAreDereferencedAndBorrowed() {
        check(
            """
            use core::Rc;

            #[derive(Clone)]
            struct Point { x: u8 }
            struct Opaque;
            impl Point {
                fn get(&self) -> u8 { self.x }
                fn set(&mut self, x: u8) { self.x = x; }
                fn take(self) -> u8 { self.x }
            }
            trait Named { fn name(&self) -> &str; }
            impl Named for Point { fn name(&self) -> &str { "point" } }

            fn derefs(boxed: Box<Point>, shared: Rc<Point>, twice: &&Point, mut owned: Point, list: Vec<Point>, text: String) {
                let a/*: u8*/ = boxed.get/*=> Point::get*/();
                let b/*: u8*/ = shared.x/*=> Point.x*/;
                let c/*: u8*/ = twice.get/*=> Point::get*/();
                owned.set/*=> Point::set*/(1);
                let d/*: &str*/ = boxed.name/*=> <Point as Named>::name | Named::name*/();
                let e/*: usize*/ = list.len/*=> Vec<T, A>::len*/();
                let f/*: bool*/ = list.is_empty();
                let g/*: Option<&Point>*/ = list.first/*=> RefSlice<'a, T>::first*/();
                let h/*: &[u8]*/ = text.as_bytes/*=> String::as_bytes*/();
                let i/*: &[u8]*/ = "abc".as_bytes/*=> RefStr<'a>::as_bytes*/();
                let j/*: usize*/ = text.len/*=> RefStr<'a>::len*/();
                let k/*: &Point*/ = &list[0];
                let l/*: &[Point]*/ = &list[1..3];
                let m/*: u8*/ = list[0].x;
                let n/*: Point*/ = *boxed;
                let o/*: &Point*/ = &*shared;
                let array/*: [u8; 3]*/ = [1u8, 2, 3];
                let p/*: usize*/ = array.len();
                let q/*: Iter<u8>*/ = array.iter();
                let s/*: &[u8]*/ = &array[..];
                let t: &[u8] = &array;
                let u/*: Chars*/ = text.chars();
                let v/*: u8*/ = owned.take();
                let w/*: Point*/ = owned.clone();
                let x/*: Rc<Point>*/ = shared.clone/*=> <Rc<T> as Clone>::clone | Clone::clone*/();
                let y/*: String*/ = text.clone();
                let z/*: Option<&Point>*/ = list.as_slice().first();
                // Nothing clones an `Opaque`: no method is found, and no type is guessed.
                let none/*: {unknown}*/ = Opaque.clone();
            }

            fn wide(bytes: &[u8], mut_bytes: &mut [u8], text: &str, lent: &&[u8]) {
                let a/*: usize*/ = bytes.len();
                let b/*: Option<&u8>*/ = bytes.first();
                let c/*: u8*/ = bytes[0];
                let d/*: &[u8]*/ = &bytes[1..];
                let e/*: (&[u8], &[u8])*/ = bytes.split_at(1);
                let f/*: IterMut<u8>*/ = mut_bytes.iter_mut();
                let g/*: usize*/ = mut_bytes.len();
                let h/*: Chars*/ = text.chars();
                let i/*: bool*/ = text.is_empty();
                let j/*: usize*/ = lent.len();
                let k/*: Vec<u8>*/ = bytes.to_vec();
                let l/*: String*/ = text.to_string/*=> <str as ToString>::to_string | ToString::to_string*/();
            }
            """
        )
    }

    fun testAnArrayWhoseLengthIsNotWorkedOutIsIndexedAsAnyOther() {
        check(
            """
            fn limit() -> usize { 4 }
            const BLOCKS: usize = limit();
            struct Run { first: u32, len: u32 }

            fn link(edges: &[Run; BLOCKS], array: &mut [u8; 3], n: usize) {
                let a/*: u32*/ = edges[n].len;
                let b/*: &Run*/ = &edges[0];
                match array {
                    [first, rest/*: &mut [u8; {unknown}]*/ @ ..] if rest[0]/*: u8*/ > *first => rest[1] = *first,
                    _ => {}
                }
            }
            """
        )
    }

    fun testTheFormsOfALibraryTypeForSlicesTextAndObjects() {
        check(
            """
            use core::Rc;

            struct Point { x: u8, y: u8 }
            trait Named { fn name(&self) -> &str; }
            fn forms(shared: Rc<dyn Named>, slice: Rc<[u8]>, text: Box<str>, boxed: Box<[u16]>, lent: &Point, object: &mut dyn Named) {
                let a/*: &str*/ = shared.name/*=> Named::name*/();
                let b/*: usize*/ = slice.len/*=> RefSlice<'a, T>::len*/();
                let c/*: usize*/ = text.len();
                let d/*: Option<&u16>*/ = boxed.first();
                let e/*: Rc<dyn Named>*/ = shared.clone();
                let f/*: Rc<[u8]>*/ = slice;
                let g/*: Box<str>*/ = text;
                let h/*: &str*/ = object.name();
                let Point { x/*=> Point.x*/: i/*: &u8*/, .. } = lent;
                let j/*: u8*/ = match lent { Point { y/*=> Point.y*/: 0, .. } => 1, &Point { x, y } => x + y };
            }
            """
        )
    }

    /** `tests/language/pins`: pinned references, their methods, and what a pattern binds through them. */
    fun testPinnedReferences() {
        check(
            """
            struct Fixed(u8);
            impl !Unpin for Fixed {}
            impl Fixed {
                fn get(&pin const self) -> u8 { self.0 }
                fn number(self: &pin const Self, _other: &u8) -> &u8 { &self.0 }
                fn plain(&self) -> u8 { self.0 }
                fn set(&pin mut self, number: u8) -> u8 { self.0 = number; self.get/*=> Fixed::get*/() }
            }
            trait Peek { fn peek(&pin const self) -> u8; }
            impl Peek for Fixed { fn peek(&pin const self) -> u8 { self.get() } }
            struct Tagged<T> { pin inner: T, tag: u8 }
            impl<T: Peek> Peek for Tagged<T> {
                fn peek(&pin const self) -> u8 { self.inner.peek/*=> Peek::peek*/() + self.tag/*: u8*/ }
            }
            enum Either { Held(pin Fixed), Loose(Fixed) }
            impl Peek for Either {
                fn peek(&pin const self) -> u8 {
                    match self {
                        Either::Held(fixed/*: &pin const Fixed*/) if fixed.get() == 0 => 100,
                        Either::Held(fixed) => fixed.get(),
                        Either::Loose(fixed/*: &Fixed*/) => fixed.plain(),
                    }
                }
            }
            fn sum(first: &pin const Fixed, second: &Fixed) -> u8 { first.get() + second.plain() }

            fn is_copied() -> bool {
                let fixed = Fixed(1);
                let (plain/*: &Fixed*/, pinned/*: &pin const Fixed*/) = (&fixed, &pin const fixed);
                let copy/*: &pin const Fixed*/ = pinned;
                sum(pinned, copy) == 2 && sum(copy, plain) == 2 && fixed.get/*=> Fixed::get*/() == 1
            }

            fn step_at(all: &pin mut [Fixed], index: usize) {
                if index < all.len()/*: usize*/ { all[index].set(1)/*: u8*/; }
            }
            fn first(all: &pin const [Fixed]) -> u8 { if 0 < all.len() { all[0].get()/*: u8*/ } else { 0 } }

            fn unique(mut fixed: Fixed, lent: &pin mut Fixed, either: &pin mut Either) {
                let a/*: &pin mut Fixed*/ = &pin mut fixed;
                let b/*: u8*/ = lent.set(2);
                let c/*: u8*/ = lent.get();
                let d/*: &u8*/ = lent.number(&1);
                let e/*: u8*/ = lent.peek/*=> <Fixed as Peek>::peek | Peek::peek*/();
                if let Either::Held(held/*: &pin mut Fixed*/) = either {}
            }
            """
        )
    }

    fun testQuestionAwaitAndFor() {
        check(
            """
            use core::{ControlFlow, Poll, ready};

            fn parse(text: &str) -> Result<u8, String> { Ok(1) }
            fn questions(text: &str) -> Result<u32, String> {
                let n/*: u8*/ = parse(text)?;
                Ok(u32::from(n))
            }
            fn options(maybe: Option<u16>) -> Option<u8> {
                let n/*: u16*/ = maybe?;
                None
            }
            fn polled(polled: Poll<Option<Result<u8, u8>>>) -> Poll<Result<u8, u8>> {
                let item/*: Poll<Option<u8>>*/ = polled?;
                Poll::Pending
            }
            fn flows(flow: ControlFlow<char, u8>) -> ControlFlow<char, u32> {
                ControlFlow::Continue(flow?/*: u8*/ as u32 * 2)
            }

            async fn fetch(id: u8) -> Result<String, bool> { Ok(String::new()) }
            async fn awaits() -> Result<usize, bool> {
                let text/*: String*/ = fetch(1).await?;
                let block = async { 5u8 };
                let five/*: u8*/ = block.await;
                let ready/*: u16*/ = ready(1u16).await;
                let fetched/*: Result<String, bool>*/ = fetch(2).await;
                Ok(text.len())
            }

            fn loops(list: Vec<u8>, slice: &[bool], mut owned: Vec<char>, maybe: Option<u64>) {
                for a/*: u8*/ in list {}
                for b/*: &bool*/ in slice {}
                for c/*: &mut char*/ in &mut owned {}
                for d/*: &char*/ in &owned {}
                for e/*: i32*/ in 0..10 {}
                for f/*: usize*/ in 0..slice.len() {}
                for (g/*: usize*/, h/*: &bool*/) in slice.iter().enumerate() {}
                for i/*: char*/ in "text".chars() {}
                for j/*: u64*/ in maybe {}
                for k/*: &u8*/ in &[1u8, 2] {}
                for l/*: &char*/ in owned.iter() {}
            }
            """
        )
    }
}
