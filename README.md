# Rattle IntelliJ Plugin

IntelliJ Platform plugin for Anthropic's **Rattle** dependently typed programming language (`.rt`) and the **AnTT** proof assistant (`.antt`).

Perfect for navigating a one million line Rattle codebase.

## But why?

- Imagine you're stranded on an airplane without Wi-Fi and want to refactor your AnTT proof and don't have Fable available or anything similar running on your laptop.
- For the sake of craftsmanship.
- Neuroplasticity to learn a lot of shortcuts. Feels like playing a piano.
- Write Advent of Code in Rattle by hand to show off in social media.
- **Real reason**: artifact of time.

![demo.gif](demo.gif)

## Features

- **Rattle (`.rt`)**:
  - Lexer, PSI parser, syntax highlighter, color settings page, semantic annotator, commenting, brace matching, quote handling, and code folding
  - Support for Rattle contract clauses (`requires`, `ensures`, `always`, `panics_only_if`, `total_if`, `spec`), `ghost` items/fields/parameters, `prove!` blocks, and embedded AnTT language injection inside contracts
  - Bazel/Starlark crate graph, module/import name resolution, and macro expansion (`macro_rules!`, `#[derive(...)]`, and built-ins)
  - Type inference and trait solving powering Go to Declaration, Find Usages, Rename, Code Vision usage counts, and type-aware `.` / `::` completion (see [Resolution, Types, and Macros](#resolution-types-and-macros))
  - Structure view, Go to Symbol, in-place Rename, Safe Delete, Introduce Variable, Extract Function, and Change Signature (see [Refactorings](#refactorings))
- **AnTT (`.antt`)**:
  - Lexer, PSI parser, syntax highlighter, color settings page, and proof-hole annotator (`?hole`, `{! !}`)
  - Nested block comments (`{- ... -}`), escaped names (`«...»`), Unicode operators, and layout-sensitive declarations
  - Structure view, Go to Symbol, Find Usages, cross-file reference resolution, Unicode-aware completion, and cross-file Rename (including usages inside `.rt` contracts)
  - Optional LSP integration (`antt lsp --stdio`) in IDEs with the IntelliJ Platform LSP API
- **Bazel, Toolchain, Formatting, and Run Configurations**:
  - Bazel plugin integration to index `.rt` and `.antt` sources (new directories are picked up on Bazel sync)
  - Settings under **Settings | Languages & Frameworks | Rattle & AnTT**
  - External formatting via `rattle_format` (or `bazel run //tools/format/cli:rattle_format`) and `antt fmt --stdout`
  - Run configurations and gutter actions for incremental proof checks (`.dev`), verified builds, binary execution, tests, and `antt check`

## Resolution, Types, and Macros

- **Crate graph & name resolution**: Reads crates and dependencies from Bazel `BUILD`/`.bzl` files (falling back to `lib.rt`/`main.rt`). Builds per-crate def maps for modules, `use` imports (aliases, globs, preludes), visibility, local scopes, lifetimes, labels, and named impls.
- **Macro expansion**: Expands `macro_rules!`, `#[derive(...)]`, and compiler built-ins (`format_args!`, `cfg!`, `stringify!`, `concat!`, `include_str!`, etc.). Macro-generated items and impl members are resolved and inferred; identifiers inside macro call arguments (`assert_eq!`, `println!`, `vec!`, `matches!`) resolve, appear in Find Usages, and participate in Rename.
- **Type inference & trait solver**: Infers expression and pattern types per body with unification, expected-type coercion, closure parameter inference, autoderef/unsized places, operators, associated types, and trait solving (`where` bounds, supertraits, named impls, and blanket fallbacks). Drives member/field resolution, `Type::member` paths (in bodies and signatures), and `.` / `::` completion (fields, tuple elements, methods, variants, associated items). Does not emit type-error diagnostics.
- **Fallbacks & usage counts**: Unresolved names fall back to a project-wide name search (up to 12 files) for Go to Declaration; Find Usages, Rename, and Code Vision only count exact resolutions or unique declarations. Usage counts (**Settings | Editor | Inlay Hints | Code vision | Usages**) search up to 100 files and display `100+ usages` above that limit.
- **Known limitations**:
  - No editor type-error diagnostics; unknown types silently remain unresolved.
  - Aliased imports (`use store::Buffer as B`) navigate to `Buffer`, but Find Usages and Rename on `Buffer` do not include `B`.
  - Named-impl type identity checks (e.g., distinguishing `Set<ByX>` from `Set<Point>`) are not modelled.

## Refactorings

- **In-place Rename** for locals, items, fields, lifetimes (`'a`), labels (`'outer`), and modules:
  - Trait members (methods, associated constants, and associated types) rename together with their `impl` members and call sites.
  - `mod name;` renames together with `name.rt` (or `name/mod.rt`) and its submodule directory, and renaming the file renames the declaration.
  - Struct shorthands expand automatically (`Point { x }` → `Point { left: x }`).
  - Updates references inside contracts (`requires { count.now < 10 }`) and macro call arguments.
- **Safe Delete** for items (checks usages before deleting).
- **Introduce Variable** (`let name = expr;`):
  - Extracts a selected expression or an enclosing expression at the caret, with smart `snake_case` name suggestions and in-place rename.
  - Detects duplicate structurally-equivalent occurrences in the enclosing block (respecting shadowing) and wraps single-expression closure/match-arm bodies in blocks automatically.
- **Extract Function**:
  - Extracts a selected expression or contiguous range of statements into a new function or inherent `impl` method.
  - Infers captured parameter types, mutability/borrowing (`&T`, `&mut T`, `mut`), `self` receivers, return types, escaping `let` bindings, `async`/`.await`, and used generic parameters with matching `where` bounds.
- **Change Signature**:
  - Edits visibility, function name, return type, and parameters (add with default value, remove, reorder, rename, change type) with live signature preview.
  - Updates call sites across files (including nested calls, method calls, and UFCS calls), keeps trait methods and their `impl` methods in sync, and renames parameter references in bodies and contracts (`requires`, `ensures`, etc.).

Move and other Introduce/Extract variants (Constant, Parameter, Trait) are not yet implemented.

## Building and Testing

```sh
./gradlew test
./gradlew buildPlugin
```

To build against a specific local IDE installation, pass `-PlocalIdePath=/path/to/IntelliJ IDEA.app`.
