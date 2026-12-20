package com.anthropic.rattle.ide.rattle.types

/**
 * The outermost layer of a type, which is what impls are indexed by (`Head::fingerprint` and
 * `Impls::for_head` in the compiler). An impl for `Vec<T>` is filed under `Adt(Vec)`, one for `&T` under
 * `Ref(SHARED)`, and a blanket `impl<T: Bound> Trait for T` under nothing, so it is a candidate for every type.
 */
sealed class TyFingerprint {
    data class Adt(val def: AdtDef) : TyFingerprint()
    data class Int(val kind: IntKind) : TyFingerprint()
    data class Float(val kind: FloatKind) : TyFingerprint()
    data class Ref(val access: Access) : TyFingerprint()
    data class RawPtr(val isMutable: Boolean) : TyFingerprint()
    data object Bool : TyFingerprint()
    data object Char : TyFingerprint()
    data object Never : TyFingerprint()
    data object Tuple : TyFingerprint()
    data object Array : TyFingerprint()
    data object FnPtr : TyFingerprint()
    data object Dyn : TyFingerprint()

    /** A closure, a function's own type, an `async` block or a returned `impl Trait`: only a blanket impl fits. */
    data object Unnameable : TyFingerprint()

    companion object {
        /**
         * Null for a type whose head is not known or is a parameter, so that every impl has to be looked at:
         * a type parameter, an associated type, an inference variable, [Ty.Unknown].
         */
        fun of(ty: Ty): TyFingerprint? = when (ty) {
            is Ty.Adt -> Adt(ty.def)
            is Ty.Int -> Int(ty.kind)
            is Ty.Float -> Float(ty.kind)
            is Ty.Ref -> Ref(ty.access)
            is Ty.RawPtr -> RawPtr(ty.isMutable)
            is Ty.Bool -> Bool
            is Ty.Char -> Char
            is Ty.Never -> Never
            is Ty.Tuple -> Tuple
            is Ty.Array -> Array
            is Ty.FnPtr -> FnPtr
            is Ty.Dyn -> Dyn
            is Ty.FnDef, is Ty.Closure, is Ty.AsyncBlock, is Ty.Opaque -> Unnameable
            is Ty.Param, is Ty.Projection, is Ty.Infer, is Ty.Unknown, is Ty.ConstValue -> null
        }
    }
}
