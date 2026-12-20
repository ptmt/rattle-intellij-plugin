package com.anthropic.rattle.ide.rattle.types.testing

/**
 * A miniature of `rattle/library/{core,alloc,std}`: the items that the compiler names (`#[lang = ".."]`) and
 * the shapes that typing ordinary code goes through. Each header is copied from the library, without its
 * contracts, lifetimes and `level` parameters, so that what the tests learn here holds for the real one.
 *
 * What to remember about Rattle when reading it: `&[T]`, `&mut [T]`, `&str` and `&dyn Trait` are the structs
 * `RefSlice`, `MutSlice`, `RefStr` and `RefDyn`, whose methods take `self` by value; `Vec` lends its slice
 * through `DerefSlice`, not `Deref`; `Fn`, `FnMut` and `FnOnce` are three traits with an `Output` each, tied
 * by fallback impls; and `Clone` for a `Copy` type, `Into` by `From` and `IntoIterator` for an iterator are
 * fallback impls too.
 */
internal const val MINI_CORE = """
// ---- marker.rt, clone.rt, default.rt
#[lang = "copy"] pub trait Copy {}
#[lang = "send"] pub unsafe trait Send {}
#[lang = "sync"] pub unsafe trait Sync {}
#[lang = "unpin"] pub trait Unpin {}
#[lang = "unconditional"] pub trait Unconditional {}
#[lang = "phantom_data"] pub struct PhantomData<T>;
impl<T> Copy for PhantomData<T> {}
#[lang = "pin_ref"] pub struct PinRef<P> { reference: P }

#[lang = "clone"] pub trait Clone { fn clone(&self) -> Self; }
#[lang = "clone_for_copy"] impl<T: Copy> Clone for T { fn clone(&self) -> T; }
#[lang = "clone_for_array"] impl<T: Clone, const N: usize> Clone for [T; N] { fn clone(&self) -> [T; N]; }
impl<A: Clone, B: Clone> Clone for (A, B) { fn clone(&self) -> (A, B); }

#[lang = "default"] pub trait Default { fn default() -> Self; }
impl Default for u8 { fn default() -> u8; }
impl Default for bool { fn default() -> bool; }

// ---- ops.rt
#[lang = "drop"] pub trait Drop { fn drop(&mut self); }
#[lang = "drop_for_copy"] impl<T: Copy> Drop for T { fn drop(&mut self); }

#[lang = "deref"] pub trait Deref { type Target; fn deref(&self) -> &Self::Target; }
#[lang = "deref_mut"] pub trait DerefMut: Deref { fn deref_mut(&mut self) -> &mut Self::Target; }
#[lang = "deref_slice"] pub trait DerefSlice { type Elem; fn deref(&self) -> &[Self::Elem]; }
#[lang = "deref_slice_mut"] pub trait DerefSliceMut: DerefSlice { fn deref_mut(&mut self) -> &mut [Self::Elem]; }
#[lang = "deref_str"] pub trait DerefStr { fn deref(&self) -> &str; }
#[lang = "deref_unsized"] pub trait DerefUnsized { type Ref: Copy; fn deref(&self) -> Self::Ref; }
#[lang = "deref_unsized_mut"] pub trait DerefUnsizedMut: DerefUnsized { type Mut; fn deref_mut(&mut self) -> Self::Mut; }

#[lang = "fn_once"] pub trait FnOnce<Arguments> { type Output; fn call_once(self, arguments: Arguments) -> Self::Output; }
#[lang = "fn_mut"] pub trait FnMut<Arguments> { type Output; fn call_mut(&mut self, arguments: Arguments) -> Self::Output; }
#[lang = "fn"] pub trait Fn<Arguments> { type Output; fn call(&self, arguments: Arguments) -> Self::Output; }
#[lang = "fn_mut_for_fn"]
impl<Arguments, R, F: Fn<Arguments, Output = R>> FnMut<Arguments> for F {
    type Output = R;
    fn call_mut(&mut self, arguments: Arguments) -> R;
}
#[lang = "fn_once_for_fn_mut"]
impl<Arguments, R, F: FnMut<Arguments, Output = R> + Drop> FnOnce<Arguments> for F {
    type Output = R;
    fn call_once(self, arguments: Arguments) -> R;
}

#[lang = "index"] pub trait Index<I> { type Output; fn index(&self, index: I) -> &Self::Output; }
#[lang = "index_mut"] pub trait IndexMut<I>: Index<I> { fn index_mut(&mut self, index: I) -> &mut Self::Output; }

#[lang = "add"] pub trait Add<Other = Self> { type Output; fn add(self, other: Other) -> Self::Output; }
#[lang = "sub"] pub trait Sub<Other = Self> { type Output; fn sub(self, other: Other) -> Self::Output; }
#[lang = "mul"] pub trait Mul<Other = Self> { type Output; fn mul(self, other: Other) -> Self::Output; }
#[lang = "neg"] pub trait Neg { type Output; fn neg(self) -> Self::Output; }
#[lang = "not"] pub trait Not { type Output; fn not(self) -> Self::Output; }
#[lang = "add_assign"] pub trait AddAssign<Other = Self> { fn add_assign(&mut self, other: Other); }
impl Add for u8 { type Output = u8; fn add(self, other: u8) -> u8; }
impl Add for i32 { type Output = i32; fn add(self, other: i32) -> i32; }
impl Add for usize { type Output = usize; fn add(self, other: usize) -> usize; }
impl Add for f64 { type Output = f64; fn add(self, other: f64) -> f64; }

#[lang = "range"] pub struct Range<T> { pub start: T, pub end: T }
#[lang = "range_inclusive"] pub struct RangeInclusive<T> { start: T, end: T, is_exhausted: bool }
#[lang = "range_from"] pub struct RangeFrom<T> { pub start: T }
#[lang = "range_to"] pub struct RangeTo<T> { pub end: T }
#[lang = "range_full"] pub struct RangeFull;
#[lang = "control_flow"] pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }

// ---- cmp.rt and lang/rust/traits.rt
#[lang = "partial_eq"] pub trait PartialEq {}
#[lang = "eq"] pub trait Eq: PartialEq {}
#[lang = "partial_ord"] pub trait PartialOrd: PartialEq {}
#[lang = "ord"] pub trait Ord: Eq + PartialOrd {}
pub enum Ordering { Less, Equal, Greater }
#[lang = "loose_partial_eq"] pub trait LoosePartialEq<Other = Self> { fn eq(&self, other: &Other) -> bool; }
#[lang = "loose_partial_ord"] pub trait LoosePartialOrd<Other = Self>: LoosePartialEq<Other> { fn partial_cmp(&self, other: &Other) -> Option<Ordering>; }
#[lang = "loose_by_partial_eq"] impl<T: PartialEq> LoosePartialEq for T { fn eq(&self, other: &T) -> bool; }
#[lang = "loose_by_partial_ord"] impl<T: PartialOrd> LoosePartialOrd for T { fn partial_cmp(&self, other: &T) -> Option<Ordering>; }
impl PartialEq for &str {}

// ---- convert.rt
#[lang = "from"] pub trait From<T> { fn from(value: T) -> Self; }
#[lang = "into"] pub trait Into<T> { fn into(self) -> T; }
impl<T> From<T> for T { fn from(value: T) -> T; }
#[lang = "into_by_from"] impl<T, U: From<T>> Into<U> for T { fn into(self) -> U; }
#[lang = "try_from"] pub trait TryFrom<T> { type Error; fn try_from(value: T) -> Result<Self, Self::Error>; }
#[str_form(AsStr)] #[slice_form(AsSlice)] pub trait AsRef<T> { fn as_ref(&self) -> &T; }
pub trait AsStr { fn as_ref(&self) -> &str; }
pub trait AsSlice<T> { fn as_ref(&self) -> &[T]; }
impl From<u8> for u32 { fn from(value: u8) -> u32; }
impl From<u8> for u64 { fn from(value: u8) -> u64; }
impl From<u16> for u32 { fn from(value: u16) -> u32; }

// ---- option.rt, result.rt, task.rt
#[lang = "option"] pub enum Option<T> { None, Some(T) }
impl<T: Copy> Copy for Option<T> {}
impl<T: Clone> Clone for Option<T> { fn clone(&self) -> Option<T>; }
impl<T> Default for Option<T> { fn default() -> Option<T>; }
impl<T> Option<T> {
    pub fn is_some(&self) -> bool;
    pub fn as_ref(&self) -> Option<&T>;
    pub fn as_mut(&mut self) -> Option<&mut T>;
    pub fn unwrap(self) -> T;
    pub fn unwrap_or(self, default: T) -> T;
    pub fn map<U, F: FnOnce(T) -> U>(self, function: F) -> Option<U>;
    pub fn and_then<U, F: FnOnce(T) -> Option<U>>(self, function: F) -> Option<U>;
    pub fn ok_or<E>(self, error: E) -> Result<T, E>;
    pub fn take(&mut self) -> Option<T>;
}
impl<T> IntoIterator for Option<T> { type Item = T; type IntoIter = OptionIter<T>; fn into_iter(self) -> OptionIter<T>; }
pub struct OptionIter<T> { item: Option<T> }
impl<T> Iterator for OptionIter<T> { type Item = T; fn next(&mut self) -> Option<T>; }

#[lang = "result"] pub enum Result<T, E> { Ok(T), Err(E) }
impl<T, E> Result<T, E> {
    pub fn is_ok(&self) -> bool;
    pub fn ok(self) -> Option<T>;
    pub fn unwrap(self) -> T;
    pub fn map<U, F: FnOnce(T) -> U>(self, function: F) -> Result<U, E>;
    pub fn map_err<F, O: FnOnce(E) -> F>(self, function: O) -> Result<T, F>;
}
#[lang = "poll"] pub enum Poll<T> { Pending, Ready(T) }
#[lang = "context"] pub struct Context { waker: usize }

// ---- future.rt
#[lang = "future"] pub trait Future { type Output; fn poll(&pin mut self, context: &mut Context) -> Poll<Self::Output>; }
#[lang = "into_future"] pub trait IntoFuture { type Output; type IntoFuture: Future<Output = Self::Output>; fn into_future(self) -> Self::IntoFuture; }
impl<F: Future> IntoFuture for F { type Output = F::Output; type IntoFuture = F; fn into_future(self) -> F; }
pub trait DynFuture { type Output; fn poll(this: PinDyn<Self>, context: &mut Context) -> Poll<Self::Output>; }
impl<F: Future + Unpin> Future for &mut F { type Output = F::Output; fn poll(&pin mut self, context: &mut Context) -> Poll<F::Output>; }
impl<F: Future> Future for &pin mut F { type Output = F::Output; fn poll(&pin mut self, context: &mut Context) -> Poll<F::Output>; }
impl<D: DynFuture> Future for PinDyn<D> { type Output = D::Output; fn poll(&pin mut self, context: &mut Context) -> Poll<D::Output>; }
pub struct Ready<T>(Option<T>);
impl<T> Future for Ready<T> { type Output = T; fn poll(&pin mut self, context: &mut Context) -> Poll<T>; }
pub fn ready<T>(value: T) -> Ready<T>;

// ---- iter
#[lang = "iterator"]
pub trait Iterator {
    type Item;
    fn next(&mut self) -> Option<Self::Item>;
    fn size_hint(&self) -> (usize, Option<usize>);
    final fn by_ref(&mut self) -> &mut Self;
    final fn map<B, F>(self, function: F) -> Map<Self, F> where F: FnMut(Self::Item) -> B;
    final fn filter<P>(self, predicate: P) -> Filter<Self, P> where P: FnMut(&Self::Item) -> bool;
    final fn enumerate(self) -> Enumerate<Self>;
    final fn zip<U: IntoIterator>(self, other: U) -> Zip<Self, U::IntoIter>;
    final fn cloned<T: Clone>(self) -> Cloned<Self> where Self: Iterator<Item = &T>;
    final fn fold<B, F>(self, start: B, function: F) -> B where F: FnMut(B, Self::Item) -> B;
    final fn collect<B: FromIterator<Self::Item>>(self) -> B;
    fn count(self) -> usize;
    fn last(self) -> Option<Self::Item>;
}
#[lang = "into_iterator"]
pub trait IntoIterator {
    type Item;
    type IntoIter: Iterator<Item = Self::Item>;
    fn into_iter(self) -> Self::IntoIter;
}
#[lang = "into_iterator_for_iterator"]
impl<T, I: Iterator<Item = T>> IntoIterator for I { type Item = T; type IntoIter = I; fn into_iter(self) -> I; }
impl<T, I: Iterator<Item = T>> Iterator for &mut I { type Item = T; fn next(&mut self) -> Option<T>; }
pub trait DynIterator { type Item; fn next(this: MutDyn<Self>) -> Option<Self::Item>; }
impl<D: DynIterator> Iterator for MutDyn<D> { type Item = D::Item; fn next(&mut self) -> Option<D::Item>; }
pub trait FromIterator<A> { fn from_iter<I: Iterator<Item = A>>(items: I) -> Self; }

pub struct Map<I, F> { iter: I, function: F }
impl<B, I: Iterator, F: FnMut(I::Item) -> B> Iterator for Map<I, F> { type Item = B; fn next(&mut self) -> Option<B>; }
pub struct Filter<I, P> { iter: I, predicate: P }
impl<I: Iterator, P: FnMut(&I::Item) -> bool> Iterator for Filter<I, P> { type Item = I::Item; fn next(&mut self) -> Option<I::Item>; }
pub struct Enumerate<I> { iter: I, count: usize }
impl<I: Iterator> Iterator for Enumerate<I> { type Item = (usize, I::Item); fn next(&mut self) -> Option<(usize, I::Item)>; }
pub struct Zip<A, B> { a: A, b: B }
impl<A: Iterator, B: Iterator> Iterator for Zip<A, B> { type Item = (A::Item, B::Item); fn next(&mut self) -> Option<(A::Item, B::Item)>; }
pub struct Cloned<I> { iter: I }
impl<'a, T: Clone, I: Iterator<Item = &'a T>> Iterator for Cloned<I> { type Item = T; fn next(&mut self) -> Option<T>; }

pub trait Step {}
impl Step for u8 {}
impl Step for i32 {}
impl Step for usize {}
impl<T: Step> Iterator for Range<T> { type Item = T; fn next(&mut self) -> Option<T>; }

// ---- ptr.rt, slice.rt, str.rt, object.rt
#[lang = "non_null"] pub struct NonNull<T>;
impl<T> Copy for NonNull<T> {}
impl<T> !Send for NonNull<T> {}
impl<T> !Sync for NonNull<T> {}

#[lang = "ref_slice"] pub struct RefSlice<'a, T> { start: NonNull<T>, len: usize }
impl<T> Copy for RefSlice<'_, T> {}
unsafe impl<T: Sync> Send for RefSlice<'_, T> {}
impl<'a, T> RefSlice<'a, T> {
    pub const fn len(self) -> usize;
    pub const fn is_empty(self) -> bool;
    pub fn iter(self) -> Iter<'a, T>;
    pub fn first(self) -> Option<&'a T>;
    pub fn get<I: SliceIndex<Self>>(self, index: I) -> Option<I::Output>;
    pub const fn split_at(self, middle: usize) -> (&'a [T], &'a [T]);
    pub fn to_vec(self) -> Vec<T> where T: Clone;
}
#[lang = "rust_ref_slice"]
impl<'a, T> RefSlice<'a, T> {
    pub const fn split_at(self, middle: usize) -> (&'a [T], &'a [T]);
}
#[lang = "mut_slice"] pub struct MutSlice<'a, T> { start: NonNull<T>, len: usize }
impl<'a, T> MutSlice<'a, T> {
    pub fn iter_mut(self) -> IterMut<'a, T>;
    pub fn swap(self, a: usize, b: usize);
    pub const fn split_at_mut(self, middle: usize) -> (&'a mut [T], &'a mut [T]);
}
impl<'a, T> Default for &'a [T] { fn default() -> &'a [T]; }

pub struct Iter<'a, T> { items: &'a [T], index: usize }
impl<'a, T> Iterator for Iter<'a, T> { type Item = &'a T; fn next(&mut self) -> Option<&'a T>; }
pub struct IterMut<'a, T> { items: &'a mut [T] }
impl<'a, T> Iterator for IterMut<'a, T> { type Item = &'a mut T; fn next(&mut self) -> Option<&'a mut T>; }
impl<'a, T> IntoIterator for &'a [T] { type Item = &'a T; type IntoIter = Iter<'a, T>; fn into_iter(self) -> Iter<'a, T>; }
impl<'a, T> IntoIterator for &'a mut [T] { type Item = &'a mut T; type IntoIter = IterMut<'a, T>; fn into_iter(self) -> IterMut<'a, T>; }
impl<'a, T, const N: usize> IntoIterator for &'a [T; N] { type Item = &'a T; type IntoIter = Iter<'a, T>; fn into_iter(self) -> Iter<'a, T>; }

#[lang = "subslice"]
pub trait SliceIndex<S> { type Output; fn get(self, slice: S) -> Option<Self::Output>; fn index(self, slice: S) -> Self::Output; }
impl<'a, T> SliceIndex<&'a [T]> for Range<usize> { type Output = &'a [T]; }
impl<'a, T> SliceIndex<&'a mut [T]> for Range<usize> { type Output = &'a mut [T]; }
impl<'a, T> SliceIndex<&'a [T]> for RangeFrom<usize> { type Output = &'a [T]; }
impl<'a, T> SliceIndex<&'a mut [T]> for RangeFrom<usize> { type Output = &'a mut [T]; }
impl<'a, T> SliceIndex<&'a [T]> for RangeTo<usize> { type Output = &'a [T]; }
impl<'a, T> SliceIndex<&'a mut [T]> for RangeTo<usize> { type Output = &'a mut [T]; }
impl<'a, T> SliceIndex<&'a [T]> for RangeFull { type Output = &'a [T]; }
impl<'a, T> SliceIndex<&'a mut [T]> for RangeFull { type Output = &'a mut [T]; }

#[lang = "ref_str"] pub struct RefStr<'a> { bytes: &'a [u8] }
impl Copy for RefStr<'_> {}
impl<'a> RefStr<'a> {
    pub const fn len(self) -> usize;
    pub const fn is_empty(self) -> bool;
    pub const fn as_bytes(self) -> &'a [u8];
    pub fn chars(self) -> Chars<'a>;
}
pub struct Chars<'a> { text: &'a str }
impl<'a> Iterator for Chars<'a> { type Item = char; fn next(&mut self) -> Option<char>; }
impl Default for &str { fn default() -> &str; }

#[lang = "ref_dyn"] pub struct RefDyn<'a, D> { data: NonNull<u8>, table: NonNull<()> }
impl<D> Copy for RefDyn<'_, D> {}
#[lang = "mut_dyn"] pub struct MutDyn<'a, D> { data: NonNull<u8>, table: NonNull<()> }
#[lang = "pin_dyn"] pub struct PinDyn<'a, D> { data: NonNull<u8>, table: NonNull<()> }

// ---- alloc: boxed.rt, object.rt, vec.rt
pub trait Allocator {}
pub struct Global;
impl Copy for Global {}
impl Allocator for Global {}

#[str_form(BoxStr)] #[slice_form(BoxSlice)] #[dyn_form(BoxDyn)]
pub struct Box<T, A: Allocator = Global>(NonNull<T>, A);
impl<T> Box<T> { pub fn new(value: T) -> Box<T>; }
impl<T, A: Allocator> Deref for Box<T, A> { type Target = T; fn deref(&self) -> &T; }
impl<T, A: Allocator> DerefMut for Box<T, A> { fn deref_mut(&mut self) -> &mut T; }
impl<T: Clone> Clone for Box<T> { fn clone(&self) -> Box<T>; }
impl<T> From<T> for Box<T> { fn from(value: T) -> Box<T>; }
#[lang = "box_dyn"] pub struct BoxDyn<D> { data: NonNull<u8>, table: NonNull<()> }
pub struct BoxSlice<T> { start: NonNull<T>, len: usize }
impl<T> DerefSlice for BoxSlice<T> { type Elem = T; fn deref(&self) -> &[T]; }
impl<T> DerefSliceMut for BoxSlice<T> { fn deref_mut(&mut self) -> &mut [T]; }
pub struct BoxStr { bytes: BoxSlice<u8> }
impl DerefStr for BoxStr { fn deref(&self) -> &str; }

pub struct Vec<T, A: Allocator = Global> { start: NonNull<T>, len: usize, capacity: usize, alloc: A }
impl<T> Vec<T> {
    pub const fn new() -> Vec<T>;
    pub fn with_capacity(capacity: usize) -> Vec<T>;
}
impl<T, A: Allocator> Vec<T, A> {
    pub fn is_empty(&self) -> bool;
    pub fn capacity(&self) -> usize;
    pub fn as_slice(&self) -> &[T];
    pub fn push(&mut self, value: T);
    pub fn pop(&mut self) -> Option<T>;
    pub fn len(&self) -> usize;
}
impl<T, A: Allocator> DerefSlice for Vec<T, A> { type Elem = T; fn deref(&self) -> &[T]; }
impl<T, A: Allocator> DerefSliceMut for Vec<T, A> { fn deref_mut(&mut self) -> &mut [T]; }
impl<T: Clone, A: Allocator + Copy> Clone for Vec<T, A> { fn clone(&self) -> Vec<T, A>; }
impl<T> Default for Vec<T> { fn default() -> Vec<T>; }
impl<T> Index<usize> for Vec<T> { type Output = T; fn index(&self, index: usize) -> &T; }
impl<T> IndexMut<usize> for Vec<T> { fn index_mut(&mut self, index: usize) -> &mut T; }
impl<T, A: Allocator> IntoIterator for Vec<T, A> { type Item = T; type IntoIter = IntoIter<T, A>; fn into_iter(self) -> IntoIter<T, A>; }
impl<'a, T> IntoIterator for &'a Vec<T> { type Item = &'a T; type IntoIter = Iter<'a, T>; fn into_iter(self) -> Iter<'a, T>; }
impl<'a, T> IntoIterator for &'a mut Vec<T> { type Item = &'a mut T; type IntoIter = IterMut<'a, T>; fn into_iter(self) -> IterMut<'a, T>; }
impl<T> FromIterator<T> for Vec<T> { fn from_iter<I: Iterator<Item = T>>(items: I) -> Vec<T>; }
impl<'a, T: Clone> From<&'a [T]> for Vec<T> { fn from(items: &'a [T]) -> Vec<T>; }
impl<T, const N: usize> From<[T; N]> for Vec<T> { fn from(items: [T; N]) -> Vec<T>; }
pub struct IntoIter<T, A: Allocator = Global> { vec: Vec<T, A> }
impl<T, A: Allocator> Iterator for IntoIter<T, A> { type Item = T; fn next(&mut self) -> Option<T>; }

// ---- std: string.rt, rc.rt
pub struct String { bytes: Vec<u8> }
impl String {
    pub const fn new() -> String;
    pub fn as_bytes(&self) -> &[u8];
    pub fn as_str(&self) -> &str;
    pub fn push_str(&mut self, text: &str);
}
impl DerefStr for String { fn deref(&self) -> &str; }
impl Clone for String { fn clone(&self) -> String; }
impl Default for String { fn default() -> String; }
impl PartialEq for String {}
impl From<&str> for String { fn from(text: &str) -> String; }
impl From<char> for String { fn from(c: char) -> String; }
impl FromIterator<char> for String { fn from_iter<I: Iterator<Item = char>>(items: I) -> String; }
impl AsStr for String { fn as_ref(&self) -> &str; }
pub trait ToString { fn to_string(&self) -> String; }
impl ToString for str { fn to_string(&self) -> String; }
impl ToString for u8 { fn to_string(&self) -> String; }

#[str_form(RcStr)] #[slice_form(RcSlice)] #[dyn_form(RcDyn)]
pub struct Rc<T>(NonNull<T>);
impl<T> Rc<T> { pub fn new(value: T) -> Rc<T>; pub fn strong_count(this: &Rc<T>) -> usize; }
impl<T> Deref for Rc<T> { type Target = T; fn deref(&self) -> &T; }
impl<T> Clone for Rc<T> { fn clone(&self) -> Rc<T>; }
impl<T> From<T> for Rc<T> { fn from(value: T) -> Rc<T>; }
pub struct RcDyn<D> { data: NonNull<u8>, table: NonNull<()> }
impl<D> DerefUnsized for RcDyn<D> { type Ref = RefDyn<D>; fn deref(&self) -> RefDyn<D>; }
impl<D> Clone for RcDyn<D> { fn clone(&self) -> RcDyn<D>; }
pub struct RcSlice<T> { start: NonNull<T>, len: usize }
impl<T> DerefSlice for RcSlice<T> { type Elem = T; fn deref(&self) -> &[T]; }
pub struct RcStr { bytes: RcSlice<u8> }
impl DerefStr for RcStr { fn deref(&self) -> &str; }
"""
