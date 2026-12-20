package com.anthropic.rattle.ide.rattle.types.psi

/** What the solver decides in a body: generics, associated types, closures, bounds, `dyn`, named impls. */
class RattleInferenceTraitsTest : RattleInferenceTestCase() {
    fun testGenericFunctionsAndTurbofish() {
        check(
            """
            fn same<T>(value: T) -> T { value }
            fn pair<A, B>(a: A, b: B) -> (A, B) { (a, b) }
            struct Stack<T> { items: Vec<T> }
            impl<T> Stack<T> {
                fn new() -> Stack<T> { Stack { items: Vec::new() } }
                fn push(&mut self, item: T) { self.items.push/*=> Vec<T, A>::push*/(item) }
                fn pop(&mut self) -> Option<T> { self.items.pop() }
                fn map<U, F: FnOnce(T) -> U>(self, f: F) -> Stack<U> { Stack::new() }
            }

            fn generics() {
                let a/*: u8*/ = same(1u8);
                let b/*: (bool, char)*/ = pair(true, 'x');
                let c/*: u16*/ = same::<u16>(1);
                let mut stack/*: Stack<u64>*/ = Stack::new();
                stack.push(1u64);
                let top/*: Option<u64>*/ = stack.pop();
                let other/*: Stack<i32>*/ = Stack::<i32>::new();
                let d/*: Vec<bool>*/ = Vec::<bool>::with_capacity(1);
                let wide/*: u32*/ = u32::from(1u8);
                let into: u64 = 1u8.into();
                let v/*: Vec<u8>*/ = (0..3u8).collect::<Vec<u8>>();
                let w/*: Vec<u8>*/ = (0..3u8).collect::<Vec<_>>();
                let mapped/*: Stack<bool>*/ = other.map(|n/*: i32*/| n > 0);
                let text/*: String*/ = String::from("abc");
                let default: Vec<u8> = Default::default()/*: Vec<u8>*/;
                let cloned/*: Vec<u8>*/ = v.clone();
            }
            """
        )
    }

    fun testIteratorChainsGoThroughAssociatedTypes() {
        check(
            """
            fn chains(names: &Vec<String>, numbers: Vec<u8>) {
                let iter/*: Iter<String>*/ = names.iter();
                for name/*: &String*/ in names {}
                for (index/*: usize*/, name/*: &String*/) in names.iter().enumerate() {}
                let lens = names.iter().map(|name/*: &String*/| name.len()/*: usize*/);
                let first_len/*: Option<usize>*/ = lens.last();
                let first/*: Option<&String>*/ = names.iter().next();
                let long: Vec<&String> = names.iter().filter(|name/*: &&String*/| name.len() > 3).collect();
                let doubled/*: Vec<u8>*/ = numbers.iter().map(|n/*: &u8*/| *n + 1).collect::<Vec<u8>>();
                let zipped/*: Option<(&String, u8)>*/ = names.iter().zip(numbers).next();
                let count/*: usize*/ = "text".chars().filter(|c/*: &char*/| *c == 'x').count();
                let total/*: u32*/ = names.iter().fold(0u32, |sum/*: u32*/, name/*: &String*/| sum + 1);
                let copied/*: Option<String>*/ = names.iter().cloned().last();
                let hint/*: (usize, Option<usize>)*/ = names.iter().size_hint();
            }

            fn generic<I: Iterator<Item = u8>, J>(items: I, others: J) -> Option<J::Item> where J: IntoIterator, J::Item: Clone {
                for item/*: u8*/ in items {}
                let mut iter/*: J::IntoIter*/ = others.into_iter();
                let first/*: Option<J::Item>*/ = iter.next();
                first.clone()/*: Option<J::Item>*/
            }
            """
        )
    }

    fun testClosuresLearnTheirParametersFromTheCall() {
        check(
            """
            use core::Ordering;

            fn apply<A, R, F: Fn(A) -> R>(f: F, value: A) -> R { f(value)/*: R*/ }
            fn twice(f: impl Fn(u8) -> u8, value: u8) -> u8 { f(f(value))/*: u8*/ }
            fn boxed(f: Box<dyn Fn(&str) -> usize>) -> usize { f("text")/*: usize*/ }
            fn pointer(f: fn(u8, bool) -> char) -> char { f(1, true)/*: char*/ }

            // The bounds of a `where` clause, with a contract after it (`library/core/src/cmp/extremes.rt`).
            pub fn min_by<T: Drop, F>(first: T, second: T, compare: F) -> T
            where
                F: FnOnce(&T, &T) -> Ordering + Unconditional,
                ensures { result ≡ first }
            {
                let order/*: Ordering*/ = compare(&first, &second);
                first
            }

            fn closures(list: Vec<u16>, maybe: Option<&str>) {
                let add = |a: u8, b: u8| a + b;
                let sum/*: u8*/ = add(1, 2);
                let length/*: usize*/ = apply(|text/*: &str*/| text.len(), "abc");
                let doubled/*: u8*/ = twice(|n/*: u8*/| n * 2, 4);
                let len/*: Option<usize>*/ = maybe.map(|text/*: &str*/| text.len());
                let chained/*: Option<bool>*/ = maybe.and_then(|text| if text.is_empty() { None } else { Some(true) });
                let later = |value| value;
                let decided/*: u64*/ = later(1u64);
                let unit = || {};
                let nothing/*: ()*/ = unit();
                let annotated = |x| -> u32 { x };
                let moved = move |n: u16| list.len() + n as usize;
                let size/*: usize*/ = moved(1);
                let by_pointer: fn(u8) -> u8 = |n/*: u8*/| n;
                let character/*: char*/ = pointer(|n/*: u8*/, flag/*: bool*/| 'x');
            }
            """
        )
    }

    fun testMethodsOfBoundsAndOfImpls() {
        check(
            """
            trait Shape {
                const SIDES: u8;
                type Unit;
                fn area(&self) -> u32;
                fn unit(&self) -> Self::Unit;
                fn describe(&self) -> u32 { self.area/*=> Shape::area*/() }
                fn make() -> Self;
            }
            struct Square(u32);
            impl Shape for Square {
                const SIDES: u8 = 4;
                type Unit = u16;
                fn area(&self) -> u32 { self.0 * self.0 }
                fn unit(&self) -> u16 { 1 }
                fn make() -> Square { Square(1) }
            }

            fn bounds<S: Shape>(shape: &S, other: impl Shape<Unit = bool>) {
                let a/*: u32*/ = shape.area/*=> Shape::area*/();
                let b/*: S::Unit*/ = shape.unit();
                let c/*: bool*/ = other.unit/*=> Shape::unit*/();
                let d/*: u8*/ = S::SIDES/*=> Shape::SIDES*/;
                let e/*: S*/ = S::make/*=> Shape::make*/();
                let f/*: u32*/ = S::area(shape);
                let g/*: u32*/ = <S as Shape>::area(shape);
                let h/*: u32*/ = Shape::area(shape);
            }

            fn concrete(square: Square) {
                let a/*: u32*/ = square.area/*=> <Square as Shape>::area | Shape::area*/();
                let b/*: u16*/ = square.unit();
                let c/*: u8*/ = Square::SIDES;
                let d/*: Square*/ = Square::make();
                let e/*: u16*/ = <Square as Shape>::unit(&square);
                let f: Square = Shape::make()/*: Square*/;
                let g/*: u32*/ = square.describe/*=> Shape::describe*/();
                let h/*: u16*/ = Shape::unit(&square);
            }

            fn objects(shape: &dyn Shape<Unit = u8>, boxed: Box<dyn Shape<Unit = char>>, list: &[Box<dyn Shape<Unit = u8>>]) {
                let a/*: u8*/ = shape.unit/*=> Shape::unit*/();
                let b/*: u32*/ = shape.area();
                let c/*: char*/ = boxed.unit();
                for item/*: &Box<dyn Shape<Unit = u8>>*/ in list { let d/*: u32*/ = item.area(); }
            }

            trait Named { fn name(&self) -> &str; }
            trait Titled: Named { fn title(&self) -> String { String::from(self.name/*=> Named::name*/()) } }
            fn supertraits<T: Titled>(value: T, object: &dyn Titled) {
                let a/*: &str*/ = value.name/*=> Named::name*/();
                let b/*: String*/ = value.title();
                let c/*: &str*/ = object.name();
            }
            """
        )
    }

    fun testNamedImplsAreChosenByTheirName() {
        check(
            """
            trait Widen { type Wide: Copy; const BITS: u8; fn widen(self) -> Self::Wide; }
            impl Widen for u8 as Short { type Wide = u16; const BITS: u8 = 16; fn widen(self) -> u16 { self as u16 } }
            impl Widen for u8 as Long { type Wide = u64; const BITS: u8 = 64; fn widen(self) -> Self::Wide { (self as u64) << (Self::BITS/*: u8*/ - 8) } }
            struct Widened<T: Widen>(T::Wide);
            fn widened<T: Widen>(value: T) -> Widened<T> { Widened(value.widen()) }

            fn layouts() {
                let long: Long::Wide = 1/*: u64*/;
                let short: Short::Wide = 1/*: u16*/;
                let bits/*: u8*/ = Short::BITS/*=> <u8 as Widen>::BITS*/;
                let wide/*: u64*/ = Long::widen/*=> <u8 as Widen>::widen*/(1);
                // No impl is searched for by its name, so `u8` has no `Widen` here.
                let none/*: {unknown}*/ = 1u8.widen();
            }

            mod imported {
                use super::{Long, Widen};
                // An imported name is the impl of its type in the module.
                fn run() -> u64 { 1u8.widen()/*: u64*/ }
            }
            """
        )
    }
}
