package com.anthropic.rattle.ide.rattle.types

/**
 * The identity of a declaration.
 *
 * The type system never looks inside one: every fact about it comes from [TypeDatabase]. `equals` and `hashCode`
 * are those of the declaration, so that two handles to one declaration are one key, also after a reparse.
 * The PSI side implements these on its elements or on handles to them, and tests on plain objects.
 */
interface DefId

/** A declaration that may have generic parameters, bounds and `where` clauses ([TypeDatabase.generics]). */
interface GenericDef : DefId

/** A struct or an enum. Rattle has no unions. */
interface AdtDef : GenericDef

interface TraitDef : GenericDef

/** What a call can name: a function, or the constructor of a tuple struct or of an enum's variant. */
interface CallableDef : GenericDef

/** A free function, a method or an associated function. */
interface FnDef : CallableDef

/**
 * A variant of an enum, or the one variant that a struct is.
 *
 * As a value it is the constructor, so its generics are those of its struct or enum.
 */
interface VariantDef : CallableDef

interface FieldDef : DefId

interface ImplDef : GenericDef

/** `type Name<..>: Bounds;` in a trait. An impl's `type Name = ..;` is a value of it, not a declaration. */
interface AssocTypeDef : GenericDef

/** A free `type Name<..> = ..;`. The lowering expands it, so no type mentions one. */
interface TypeAliasDef : GenericDef

/** A free or an associated constant. */
interface ConstDef : GenericDef

interface StaticDef : DefId

/**
 * The hidden type of a returned `impl Trait`, or the future of an `async fn`.
 *
 * Its generics are those of its function, and [TypeDatabase.opaqueData] has what it promises.
 */
interface OpaqueDef : GenericDef

/** A closure expression or an `async` block. It only tells two of them apart. */
interface ClosureDef : DefId

/** A type or a const parameter. A trait's `Self` is a type parameter, the first of the trait's. */
interface GenericParamDef : DefId

/** This includes the anonymous parameter that an `impl Trait` in argument position stands for. */
interface TypeParamDef : GenericParamDef

interface ConstParamDef : GenericParamDef
