package com.anthropic.rattle.ide.rattle.types.psi

/**
 * The bodies that the compiler's own tests accept, with the types that they must have there:
 * `compiler/typeck/tests/cases/accepted.rt` and `tests/language/inference`. A type that differs here is a
 * rule of the compiler that the walker does not follow.
 */
class RattleCompilerBodiesTest : RattleInferenceTestCase() {
    fun testAcceptedBodies() {
        val file = check(ACCEPTED)
        assertAllKnown(file)
    }

    /** `tests/language/inference/src/main.rt`, without what needs more of the library than the miniature has. */
    fun testTypesThatOnlyAnImplOrABoundGives() {
        val file = check(LANGUAGE_INFERENCE)
        assertAllKnown(file)
    }

    /** `tests/language/patterns/src/main.rt`. */
    fun testPatternsOfTheLanguageTest() {
        val file = check(LANGUAGE_PATTERNS)
        assertAllKnown(file)
    }

    private companion object {
        const val LANGUAGE_INFERENCE = """
use core::{Add, ControlFlow, Index, Mul, Poll};

trait Fill<X> { fn fill(&self, value: X) -> u32; }
struct Slot<X>(Option<X>);
impl<X> Fill<X> for Slot<X> { fn fill(&self, _: X) -> u32 { 1 } }
fn fill_with_byte<F: Fill<u8>>(target: F) -> u32 { target.fill(0/*: u8*/) }

struct Percent(u8);
impl TryFrom<u8> for Percent {
    type Error = ();
    fn try_from(value: u8) -> Result<Percent, ()> { Ok(Percent(value)) }
}

fn from_the_only_impl() {
    let filled/*: u32*/ = fill_with_byte(Slot(None)/*: Slot<u8>*/);
    let tried/*: Result<Percent, ()>*/ = Percent::try_from(50/*: u8*/);
}

trait Heavy {}
impl Heavy for bool {}
struct Crate<X>(X);
impl<X: Heavy> Fill<i32> for Crate<X> { fn fill(&self, _: i32) -> u32 { 32 } }
impl<X> Fill<u8> for Crate<X> { fn fill(&self, _: u8) -> u32 { 8 } }

// The number gets its default only where both impls could hold.
fn from_the_only_impl_that_holds() {
    let only = Crate('a').fill(1/*: u8*/);
    let both = Crate(true).fill(1/*: i32*/);
}

trait Lend<X> { fn lend(&self) -> &X; }
impl<X> Lend<X> for X { fn lend(&self) -> &X { self } }

fn from_a_bound<L: Lend<Percent>>(owner: L) {
    let by_method/*: &Percent*/ = owner.lend();
    let by_path/*: &Percent*/ = L::lend(&owner);
    let field/*: u8*/ = owner.lend().0;
}

fn beside_a_bound<T: From<u8>>(_: T) { let unrelated/*: i32*/ = 300; }

#[derive(Clone, Copy)]
struct Meters(i32);
impl Add<&Meters> for Meters { type Output = Meters; fn add(self, other: &Meters) -> Meters { Meters(self.0 + other.0) } }
impl Mul<i32> for Meters { type Output = Meters; fn mul(self, factor: i32) -> Meters { Meters(self.0 * factor) } }
impl Mul<u8> for Meters { type Output = (); fn mul(self, _: u8) {} }
impl Index<&[u8]> for Meters { type Output = i32; fn index(&self, _: &[u8]) -> &i32 { &self.0 } }

fn operands() {
    let lent/*: &mut Meters*/ = &mut Meters(1);
    let sum/*: Meters*/ = Meters(2) + lent;
    let part/*: i32*/ = (Meters(2) + lent)[&[0, 0]];
    // Neither product has a type until the numbers get their default.
    let area: Meters = Meters(2) * 3/*: i32*/ * 4;
}

fn next_length(polled: Poll<Option<Result<u8, u8>>>) -> Poll<Result<u8, u32>> {
    match polled? {
        Poll::Ready(item/*: Option<u8>*/) => Poll::Ready(Ok(item.ok_or(9u16)?/*: u8*/)),
        Poll::Pending => Poll::Pending,
    }
}

fn doubled(flow: ControlFlow<char, u8>) -> ControlFlow<char, u32> {
    ControlFlow::Continue(flow?/*: u8*/ as u32 * 2)
}

// A cast's type reaches a literal through a block, but not into a branch.
fn casts() {
    let in_block/*: f32*/ = { 1.5/*: f32*/ } as f32;
    let in_branch = (if true { 1.5/*: f64*/ } else { 0.0 }) as f32;
    let unwritten: f32 = 1.5/*: f64*/ as _;
    let wide = ({ 3000000000/*: u32*/ }) as u32;
}

struct Applied<X, F: Fn(X) -> u32>(F, X);
fn apply<X>(function: impl Fn(X) -> u32, value: X) -> u32 { function(value) }

trait Beside<X> { fn beside(&self, _: &X) {} }
impl Beside<Percent> for Percent {}

// The impl says that one `&` comes off.
fn coerced_to_the_only_impl(percent: &Percent) { percent.beside/*=> Beside::beside*/(&percent); }

fn closures_come_last() {
    let Applied(function, value/*: u8*/) = Applied(|it/*: u8*/| it as u32, 7u8);
    let called/*: u32*/ = function(value);
    let applied/*: u32*/ = apply(|it/*: u8*/| it as u32, 7u8);
}
"""

        const val LANGUAGE_PATTERNS = """
fn replace<T>(place: &mut T, value: T) -> T { value }

const fn sum(numbers: &[u8]) -> u8 {
    match numbers {
        [] => 0,
        [first/*: &u8*/, rest/*: &[u8]*/ @ ..] => *first + sum(rest),
    }
}

const SIX: u8 = sum(&[1, 2, 3]);

fn reverse(mut digits: &mut [u8]) {
    while let [first/*: &mut u8*/, middle/*: &mut [u8]*/ @ .., last/*: &mut u8*/] = digits {
        *first = replace(last, *first);
        digits = middle;
    }
}

fn fill_gap(cells: &mut [Option<u8>]) {
    match *cells {
        [Some(low/*: u8*/), ref mut gap/*: &mut Option<u8>*/ @ None, Some(high), ..] if low < high => *gap = Some(low + 1),
        _ => {}
    }
}

fn slices() -> bool {
    let (mut digits/*: [u8; 5]*/, mut cells/*: [Option<u8>; 3]*/) = ([1, 2, 3, 4, 5], [Some(1), None, Some(3)]);
    let [first/*: &mut u8*/, .., last] = &mut digits;
    *first += *last - 5;
    reverse(&mut digits);
    fill_gap(&mut cells);

    match (&digits[0..5], &cells[0..3])/*: (&[u8], &[Option<u8>])*/ {
        ([5, 4, .., 2, 1], [_, Some(2), _]) => SIX == 6,
        _ => false,
    }
}

fn two_boxes() -> [Box<u8>; 2] { [Box::new(1), Box::new(2)] }

fn extends() -> bool {
    let [ref all/*: &[Box<u8>]*/ @ ..] = two_boxes()[..];
    (*all[1])/*: u8*/ == 2
}

const EXIT: &str = "exit";

fn command(name: &str, argument: &[u8]) -> u8 {
    match (name, argument) {
        (EXIT | "quit", b"") => 1,
        ("read", b"-") => 2,
        ("read", [b'-', ..]) => 3,
        _ => 0,
    }
}

fn guards() -> bool {
    let mut seen/*: u8*/ = 0;
    let mut is_even = |number: u8| {
        seen = seen * 10 + number;
        number % 2 == 0
    };

    match (Box::new(1), Box::new(2), Box::new(4)) {
        (it/*: Box<u8>*/, _, _) | (_, it, _) | (_, _, it) if is_even(*it) => *it == 2 && seen == 12,
        _ => false,
    }
}

fn same<T>(reference: &T) -> &T { reference }

fn guard_with_temporary(number: u8) -> bool {
    match same(&Some(number)) {
        Some(_) if same(&(number, 0)).0/*: u8*/ == 1 => true,
        _ => false,
    }
}

fn size(number: i8) -> u8 {
    match number {
        ..-1 => 0,
        (..=0) => 1,
        1..5 => 2,
        large/*: i8*/ @ 5.. => large as u8,
    }
}
"""

        const val ACCEPTED = """
#[derive(Clone, Copy)]
struct Point { x: u8, pub y: u64 }

#[derive(Clone, Copy)]
struct Pair(u8, pub bool);

#[derive(Clone, Copy)]
enum Shape { Empty, Circle(u8), Square { side: u8 } }

trait Area { fn area(&self) -> u8; }
trait Grow { fn grow(&mut self); }
trait Source { type Item; fn next(&self) -> Self::Item; }
trait Large { fn size(self) -> u64; }
trait Small { fn size(&self) -> u8; }

impl Area for Point { fn area(&self) -> u8 { self.x } }
impl Grow for Point { fn grow(&mut self) { self.x += 1; } }
impl Source for Point { type Item = u64; fn next(&self) -> u64 { self.y } }
impl Large for Point { fn size(self) -> u64 { 0 } }
impl Small for Point { fn size(&self) -> u8 { 0 } }

const LIMIT: u8 = 9;

fn apply<F: FnOnce(&Point) -> R, R>(f: F, point: Point) -> R { f(&point)/*: R*/ }
fn first<S: Source>(source: &S) -> S::Item { source.next()/*: S::Item*/ }
fn same<T>(value: T) -> T { value }
fn bump(value: &mut u8) -> &mut u8 { value }

fn literals_are_inferred_later() -> u64 { let small/*: u64*/ = 1; let wide = small + 5000000000/*: u64*/; wide }
fn floats(x: f32) -> f32 { let half/*: f32*/ = 0.5; -half * x + 1e-3/*: f32*/ }
fn casts(x: u8) -> i64 { x as i64 + 5000000000 as i64 + true as i64 + (1u64 << x)/*: u64*/ as i64 }
fn associated_types(point: Point) -> u64 { first(&point)/*: u64*/ + 1 }
fn receivers_choose(point: Point, lent: &Point) -> (u64, u8) { (point.size()/*: u64*/, lent.size()/*: u8*/) }
fn closures_learn_from_bounds(point: Point) -> u8 { apply(|p/*: &Point*/| p.x + p.area(), point)/*: u8*/ }
fn closures_are_called(x: u8) -> u8 { let add = |y/*: u8*/| x + y; let lent = &add; lent(add(1))/*: u8*/ }
fn pointers_to_functions(mut x: u8) -> u8 { let f: fn(&mut u8) -> &mut u8 = bump; let g = same::<u8>; g(*f(&mut x)/*: &mut u8*/)/*: u8*/ }
fn derefs(boxed: &Box<Box<Point>>) -> u8 { let point: &Point = boxed; point.x + boxed.x/*: u8*/ + boxed.area/*=> <Point as Area>::area | Area::area*/() }

fn slices(mut array: [u8; 4]) -> u8 {
    let all: &mut [u8] = &mut array;
    all[0]/*: u8*/ = 1;
    let seen: &[u8] = all;
    seen[seen.len()/*: usize*/ - 1] + array.split_at(1)/*: (&[u8], &[u8])*/.0[0]/*: u8*/
}

fn objects(mut point: Point) -> u8 {
    let changing: &mut dyn Grow = &mut point;
    changing.grow/*=> Grow::grow*/();
    let seen: &dyn Area = &point;
    seen.area()/*: u8*/
}

fn binding_modes(shape: &mut Shape, pair: &(Pair, u8)) -> u8 {
    let (Pair(a/*: &u8*/, _), ..) = pair;
    match shape {
        Shape::Circle(n/*: &mut u8*/) | Shape::Square { side: n/*: &mut u8*/ } if *n > *a => { *n = 0; 1 }
        Shape::Circle(0 | 2..=4 | LIMIT) => 2,
        Shape::Empty => return 3,
        _ => 4,
    }
}

fn questions(a: Option<u8>, b: Result<u8, bool>) -> Result<Option<u8>, bool> {
    let add = |x: u8| Some(a?/*: u8*/ + x);
    Ok(add(b?/*: u8*/)/*: Option<u8>*/)
}

fn jumps(shape: Shape) -> u8 {
    let Shape::Circle(radius/*: u8*/) = shape else { return 0 };
    let found/*: u8*/ = 'search: loop { while radius > 1 { break 'search radius; } };
    if found > 2 { return 1 } else { loop {} };
}

fn raw(value: &mut u8) -> u8 { let pointer: *mut u8 = value; let constant: *const u8 = pointer; unsafe { (*constant)/*: u8*/ } }
fn measure(f: &dyn Fn(&Point) -> u8, point: Point) -> u8 { f(&point)/*: u8*/ }
fn closures_learn_from_dyn(point: Point) -> u8 { measure(&|p/*: &Point*/| p.x, point) }
fn set(place: &mut u8, value: u8) { *place = value; }
fn reborrows_have_two_phases(place: &mut u8) { set(place, *place) }
fn closures_take_any_lifetime(mut x: u8) -> u8 { let read = |r: &u8| *r; x = read(&x); x += 1; read(&x)/*: u8*/ }

// Each result's type shows which method was chosen.
trait Choice { type Chosen; fn choose(self) -> Self::Chosen; }
impl Choice for &Point { type Chosen = u8; fn choose(self) -> u8 { 0 } }
impl Choice for &Pair { type Chosen = u8; fn choose(self) -> u8 { 0 } }
impl Choice for &[u8] { type Chosen = u8; fn choose(self) -> u8 { 0 } }
impl Choice for &mut [u8] { type Chosen = u16; fn choose(self) -> u16 { 0 } }
impl Point { fn choose(&self) -> bool { true } }
impl Pair { fn choose(&mut self) -> bool { true } }

fn inherent_methods_come_first(point: &Point) -> bool { point.choose()/*: bool*/ }
fn shared_borrows_come_first(pair: Pair) -> u8 { pair.choose()/*: u8*/ }
fn slices_are_taken_as_they_are(bytes: &mut [u8]) -> u16 { bytes.choose()/*: u16*/ }
fn an_impl_needs_its_bounds(x: &mut u8) -> u8 { x.clone()/*: u8*/ }
fn slices_coerce_through_references<'a>(bytes: &&'a [u8]) -> &'a [u8] { bytes }

trait Produce { type Made: Copy; fn produce(&self) -> Self::Made; }
trait Refine: Produce {}

trait Conditions<A: Refine, B> where B: Copy, A::Made: Produce<Made = u8> {
    fn by_method(&self, a: &A) -> A::Made { a.produce()/*: A::Made*/ }
    fn by_path(&self, a: &A) -> u8 { A::produce(a).produce()/*: u8*/ }
    fn by_copy(&self, b: &B) -> [B; 2] { [*b; 2]/*: [B; 2]*/ }
}

trait OnlyU16 {}
impl OnlyU16 for u16 {}
struct Bounded<U: OnlyU16>(U);

trait Width { type Of; }
impl Width for u16 { type Of = bool; }
impl Width for i32 { type Of = u8; }
fn width<T: Width>(_: &T) -> Option<T::Of> { None }

fn decided_by_a_structs_bound() -> Option<bool> { let n/*: u16*/ = 0; let _b = Bounded(n); width(&n)/*: Option<bool>*/ }
fn pointer_to_address(p: *const u8) -> usize { p as usize }
fn same_u16<T: OnlyU16>(x: &T) -> &T { x }
fn expected_type_decides_a_parameter(b: &Box<u16>) -> &u16 { same_u16(b)/*: &u16*/ }

// An earlier branch's type decides nothing in a later one.
trait OnlyUnique {}
impl OnlyUnique for &mut u8 {}
fn only_unique<T: OnlyUnique>(x: T) -> T { x }
fn passes_on<T>(x: T) -> T { x }
fn later_branches(flag: bool, shared: &u8, unique: &mut u8) {
    let _a/*: &u8*/ = if flag { shared } else { only_unique(&mut *unique)/*: &mut u8*/ };
    let _b/*: &u8*/ = match flag { true => shared, false => only_unique(&mut *unique) };
    let _c/*: &u8*/ = passes_on(if flag { shared } else { only_unique(&mut *unique) });
}

// The expected type doesn't decide what only a receiver has, but it does pass through an associated
// type and through `&`.
trait OnlyTwice {}
impl OnlyTwice for &&u8 {}
struct Fallback<T>(Option<T>);
impl<T: OnlyTwice> Fallback<T> { fn or<F: FnOnce() -> T>(self, f: F) -> T { f() } }
fn not_by_a_receiver(twice: &&u8) { let _r: &u8 = Fallback(None).or(|| twice)/*: &&u8*/; }
trait Takes { type Taken; fn take(self, x: Self::Taken); }
impl<'a> Takes for &'a u16 { type Taken = &'a u16; fn take(self, _x: &'a u16) {} }
fn by_an_associated_type(a: &u16, b: &Box<u16>) { a.take(same_u16(b)/*: &u16*/); }
trait OnlyOnce {}
impl OnlyOnce for &u8 {}
struct Passer;
impl Passer { fn pass<T: OnlyOnce>(&self, x: T) -> T { x } }
fn behind_a_borrow(passer: &Passer, twice: &&u8) {
    let _a: &&u8 = &passer.pass(twice)/*: &u8*/;
    let _b: &&u8 = &{ passer.pass(twice)/*: &u8*/ };
}

// A later element weakens the earlier ones, as a later branch does.
fn weakened_elements(slice: &[u8], unique: &mut u8) {
    let _slices/*: [&[u8]; 3]*/ = [&[1], slice, &[2, 3]];
    let _shared/*: [&u8; 2]*/ = [unique, &1];
}

// A path passes over an inherent member whose impl's bound fails.
struct Wrapper<T>(T);
struct Uncopied;
impl<T: Copy> Wrapper<T> { fn which() -> u8 { 1 } }
trait Which { fn which() -> bool; }
impl<T> Which for Wrapper<T> { fn which() -> bool { true } }
fn past_a_failed_impl() -> (u8, bool) { (Wrapper::<u8>::which()/*: u8*/, Wrapper::<Uncopied>::which()/*: bool*/) }
"""
    }
}
