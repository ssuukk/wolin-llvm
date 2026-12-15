## Diagnostics

Errors are `SemaException`s with a message that names the problem:

| Message | Cause |
|---|---|
| `Unsupported construct: <name>` | a v1-rejected Kotlin construct; the name identifies it (`class C`, `elvis operator`, `range expression`, …). The full catalogue is pinned by `UnsupportedTest`. |
| `Attempt reassign X Y` | mixed operand types in arithmetic/comparison/bitwise/shift, or an assignment whose value has a different type |
| `Shift count N is not less than the width W` | a constant shift count at or beyond the value's width |
| `Shift count N is negative` | a negative shift count |
| `Value out of range` | a literal that does not fit its declared type |
| `Unknown struct X` / `Unknown variable X` / `Unknown function X` | resolution failure |
| `X conversion requires an integer or float, not Y` | a conversion (`to*()`) on a non-numeric value |
| `Operator ~ is not defined for X` | `~` applied to a non-integer type |
| `rol expects 1 or 2 arguments, got N` / `ror expects 1 or 2 arguments, got N` | wrong argument count for `rol` / `ror` |
| `rol requires an integer operand, not X` / `ror requires an integer operand, not X` | non-integer value passed to `rol` / `ror` |
| `rol count must be an integer, not X` / `ror count must be an integer, not X` | non-integer rotate count passed to `rol` / `ror` |
| `uword expects 2 arguments (hi, lo), got N` / `udword expects 2 arguments (hi, lo), got N` | wrong argument count for `uword(...)` / `udword(...)` |
| `X high part must be Y, not Z` / `X low part must be Y, not Z` | wrong high or low argument type in `uword(hi, lo)` or `udword(hi, lo)` |
| `Cannot assign to val X` / `Cannot assign to val field X` | assignment to a `val`, including a parameter, a `val` struct field, or a field of a `val` struct |
| `Cannot increment a val X` / `Cannot increment a val field X` | `X++` or `X--` on a `val`, a parameter, a `val` struct field, or a field of a `val` struct |
| `The else branch of a when must be last` | `else` not in the final position |
| `when condition type X does not match subject type Y` | subject-form `when` with a mismatched condition |
| `this when expression may not match any branch` | a `when` expression with no `else` |
| `Array literal needs an array type` | `var x = [1, 2]` with no declared array type |
| `Array literal can only initialise a declaration` | an array literal in assignment or expression position |
| `Too many array elements` (with the length) | a list longer than the explicit length or index domain |
| `String initialiser needs a ubyte element type` | a string initialiser on a `uword`-element array |
| `String initialiser too long` (with the length) | a string whose bytes + NUL exceed the explicit length or index domain |
| `Array initialiser must be a list or a string` | a local array initialised from some other expression |
| `Array length must be at least 1` | an explicit array length is zero |
| `Array length N exceeds the X index range M` | an explicit length does not fit the index type |
| `Array X does not fit in the 64 KiB address space` | length × element size, or a fixed base, exceeds 64 KiB |
| `A struct value is not first class` | a struct is copied, passed, returned, or used as a value; binding it to a trait reference is allowed |
| `Cannot assign a struct value; assign a field instead` | `points[i] = ...` rather than `points[i].field = ...` |
| `Struct X has no method Y` | a method-style call whose name is not implemented for `X` |
| `Unknown trait X` | an `impl X : Y` naming no visible trait |
| `Trait X has no method Y` | a call on a trait value naming no trait method |
| `Type test requires a trait value, not X` | left operand of `is` / `!is` is not a trait value |
| `Type cast requires a trait value, not X` | left operand of `as` is not a trait value |
| `Type test target must be a trait or struct, not X` | right side of `is` / `!is` is not a trait or struct |
| `Type cast target must be a trait or struct, not X` | right side of `as` is not a trait or struct |
| `Downcast from trait T to trait U is not supported` | a trait test/cast targeting a subtrait of the source trait |
| `Trait U is not a supertrait of T` | a trait test/cast targeting an unrelated trait |
| `Safe cast 'as?' is not supported (use 'is' and 'as')` | `as?` cast |
| `Struct X does not implement trait Y` | returning, assigning, or downcasting to a struct that does not implement the trait |
| `Impl of trait X for Y is missing method Z` | a required trait method has no implementation |
| `Method X does not match trait Y` | the implementation's parameter or return types differ |
| `Trait X does not declare method Y` | an extra method in a trait impl |
| `Duplicate impl of trait X for Y` | two impls of one trait for one struct |
| `Duplicate method X in struct Y` | two methods with the same name and parameter types in one struct |
| `Duplicate method X in trait Y` | two methods with the same name and parameter types in one trait |
| `Duplicate function <sig>` | two free functions with the same name and parameter types |
| `External function X cannot be overloaded` | an `external fun` sharing a name with another function |
| `Interrupt handler X cannot be overloaded` | an `interrupt fun` sharing a name with another function |
| `No overload of X takes N arguments` | an overloaded call with no matching arity |
| `No matching overload for call to X(...)` | an overloaded call whose argument types match no candidate |
| `Ambiguous overload for call to X` | an overloaded call matching more than one candidate |
| `Ambiguous function reference X` | taking a `uword` address of an overloaded function name |
| `Method X collides with a field of Y` | a method and a field share a name |
| `this is only available in an impl method` | `this` in a free function or function literal |
| `impl for X must be in the same file as the struct` | a cross-file inherent/trait impl |
| `Struct field X is not a scalar, trait, struct or array type: Y` | an unsupported field type |
| `Struct X contains itself` | a direct or indirect recursive struct field |
| `Struct field X initialiser must be a literal or constant expression` | a runtime variable, call or other non-constant expression as a field initialiser |
| `Struct field X initialiser has type Y, not Z` | a field initialiser that does not match the field type |
| `Struct field X of struct type cannot have an initialiser` | a struct-typed field with `= …` |
| `Struct array field X must be initialised with a list or a string` | a non-list, non-string initialiser on an array field |
| `Cannot assign an array field; assign an element instead` | `p.arr = other` rather than `p.arr[i] = value` |
| `Unknown label X` | a labelled jump to a name that is not a label of the current function |
| `Label X already defined` | the same label name declared twice in one function |
| `Duplicate enum entry X` | two entries of one enum share a name |
| `Enum underlying type must be an integer type, not T` / `An enum cannot have a fixed address` | non-integer/nullable `: Type` or `^addr` on an `enum` |
| `Enum value must be a constant expression` / `Enum value must have type T, not U` | non-constant expression or type mismatch in an `enum` entry |
| `Enum value out of range` | an enum value or autonumber outside the underlying integer type's range |
| `Enum entry Y.X is not yet defined` / `Circular constant dependency involving X` | forward entry reference within an enum or cyclic `const val`/`enum` definitions |
| `Duplicate enum X` | two visible named enums share a name |
| `Enum name X is reserved` | the name is a built-in type or `CPU` |
| `Unknown enum entry X in Y` | `Y.X` names no entry of enum `Y` |
| `Enum Y is a type, not a value` | an enum name used where a value is expected |
| `Cannot assign to enum entry Y.X` | assignment to an enum entry |
| `A const declaration must be a val` | `const var x = 1` |
| `A const declaration cannot have a fixed address` | `const val x: ubyte^0xd020 = 5` |
| `A const declaration must have a scalar type` | a `const` of a `string`, an array, a struct or a trait |
| `A const declaration must be initialised with a constant expression` | a `const` with no initialiser, a runtime dependency, or an unfoldable expression |
| `A const declaration's type must match its value` | an integer literal on a `float`, a boolean literal on an integer type |
| `Cannot increment a constant X` / `Cannot decrement a constant X` | `X++` or `X--` on a constant |
| `Unsupported construct: property modifier '<kw>'` | a property modifier other than `const` or `volatile` |
| `A declaration cannot be both const and volatile` | `const` and `volatile` combined on one declaration |
| `A volatile declaration must be a var` | `volatile val x = ...` |
| `Cannot increment a value that is not an array` / `Cannot decrement a value that is not an array` | `s[i]++` or `s[i]--` on a `string` |
| `Unsupported construct: annotation` | an annotation other than `@align`, `@section`, or `@zeropage` |
| `Function X cannot be both inline and noinline` / `Method X cannot be both inline and noinline` | `inline` and `noinline` combined on one declaration |
| `An external function cannot be inline: X` / `An external function cannot be noinline: X` | `inline` or `noinline` on an `external fun` |
| `An interrupt handler cannot be inline: X` | `inline` on an `interrupt fun` |
| `naked modifier is only allowed on interrupt functions` | `naked` on a regular function or method |
| `A naked interrupt function cannot declare local variables: X` | a `val`/`var` inside a `naked interrupt fun` |
| `Abstract method X cannot be inline or noinline` | `inline` or `noinline` on a bodyless trait method |
| `Inline asm must be a constant ASCII string literal` | `asm()` without a constant literal template |
| `nop does not accept arguments` / `brk does not accept arguments` | arguments passed to `nop()` or `brk()` |
| `addrOf expects 1 argument` / `Cannot take addrOf ...` | invalid `addrOf(...)` call or non-addressable target |
| `Dynamic address is only allowed on local declarations` | runtime `^expr` on a file-scope/global variable or struct field |
| `Dynamic address must be uword, not X` / `Fixed address must be uword, not X` | `^expr` whose expression is not a `uword` |
| `Unsized array type T[] can only be a parameter or local view` | `T[]` used on a global, struct field, return type, or uninitialised local |
| `Cannot assign to read-only view` / `Cannot increment a read-only view` | mutating an element through a read-only `T[]`, `slice(...)`, or `strBytes(...)` view |
| `Cannot pass read-only view to mutable var slice parameter X` / `Cannot bind read-only view to mutable var slice X` | passing or binding a `string`, `const val` array, or read-only `T[]` to `var T[]` |
| `Cannot pass volatile array to non-volatile slice parameter X` / `Cannot bind volatile array to non-volatile slice X` | passing or binding a fixed-address (`^0xADDR`) or `volatile` array to a non-volatile `T[]` |
| `volatile parameter is only supported for unsized array types` | `volatile` parameter modifier used on a non-slice parameter |
| `Volatile byte array cannot be used in string interpolation` | interpolating a fixed-address or `volatile` byte array in `"${...}"` |
| `slice target must be an array or string, got X` / `slice offset must be an integer, got X` | non-array/non-string target or non-integer offset passed to `slice(...)` |
| `strBytes expects a string, not X` / `strBytes expects 1 argument, got N` / `strBytes does not accept lambdas or type arguments` | non-string operand, wrong arity, or a lambda/type argument on `strBytes(...)` |
| `@align requires 1 positive power-of-two integer argument` / `@align argument must be a positive power of two` | missing, non-constant, or non-power-of-two `@align(...)` argument |
| `@section requires 1 ASCII string literal argument` / `@section name cannot be empty` / `@zeropage takes no arguments` | malformed `@section` or `@zeropage` annotation |
| `Cannot combine @zeropage with @section` / `Placement annotations apply only to file-scope variables` | `@zeropage` + `@section` together, or placement annotation on local/field/fixed/scalar `const` |
| `incbin file not found: <path>` / `incbin offset ... out of bounds` / `incbin range ... exceeds` | missing resource file or out-of-range `offset`/`length` |
| `incbin requires a ubyte array element type` / `incbin can only initialise a declaration` | `incbin` used with non-`ubyte` array type or outside declaration initialiser |
| `Fixed address function X uses R for more than one parameter` / `outputs R more than once` | duplicate register or flag across inputs or outputs of a fixed-address function |
| `out parameters are only supported on fixed-address functions` | `out` parameter on a regular function or method |
| `Argument to out parameter must be a mutable variable, array element, or field` / `Cannot pass val ... to out parameter` | non-lvalue, `val`, `const`, `enum`, or `CPU.*` flag passed to an `out` parameter |
| `Struct field X cannot be const` | `const val` declared inside a `struct` body |
| `Struct field X @offset(N) precedes current offset M` | `@offset(N)` moves backwards or overlaps an earlier field or padding |
| `@offset requires 1 integer argument in 0..65535` / `@offset can only be used on struct fields` | malformed `@offset` or `@offset` used on a global or local variable |
| `pad requires 1 positive integer byte count in 1..65535` | invalid byte count or arity in struct `pad(...)` |
| `Unsupported construct: struct modifier '<kw>'` / `struct member '<name>'` / `struct annotation` | unsupported modifier, annotation, or non-`pad` member in a `struct` |
| `Read-only CPU register binding X cannot have an initialiser` / `Invalid CPU register binding X` | `val x: T^CPU.*` with `= ...` or mismatched type/register |
| `For loop variable must have an integer type, not X` / `For loop variable cannot have a fixed address` | non-integer, nullable, or `^addr` type on a `for` loop variable |
| `For loop step must be positive` | constant `step <= 0` in a `for` loop |
| `An own local declaration requires an initializer` | an `own` or `own T?` local declaration without `= ...` |
| `own T must be bound to a local variable` | an owner used as a temporary: member access/method call on a call, statement position, an `if`/loop body tail, or a `when` subject |
| `nullable owner must be bound to a local variable before checking` | `== null`/`!= null` on a temporary nullable owner expression rather than a named local or parameter |
| `nullable own T must be checked for null before use` | dereferencing, borrowing, or moving an un-narrowed `own T?` where a non-null `own T` is required |
| `own T? is only allowed as a local variable, parameter, or return type` | a nullable owner in a field, array element (including nested arrays/structs), global, or other unsupported storage |
| `reuOwn T is only allowed as a local variable, parameter, or return type` | a `reuOwn` owner anywhere outside a local, parameter, or return type, including fields, arrays, globals, fixed/CPU/volatile storage, slices, interrupt handlers, closures, function types, extension receivers, and trait values |
| `Only own T, reuOwn T, or Rc<T> can be nullable` | `?` on any type other than `own T`, `reuOwn T`, or `Rc<T>` |
| `own T must come from a call or a variable move` | a composed `if`/`when` owner value, a block tail, or another non-call, non-variable move source |
| `own T has no Drop impl` | an `own T`, owner field, or owner-array element where `T` has no visible `impl T : Drop` |
| `reuOwn T has no Drop impl` | a `reuOwn T`/`reuOwn T?` element where `T` has no visible `impl T : Drop` |
| `reuOwn T size must fit the REU cache (1..2048 bytes)` | a `reuOwn` element whose struct size is 0 or exceeds `REU_CACHE_BYTES` |
| `reuOwn T cannot contain trait or function fields` | a `reuOwn` element struct with a trait or closure field, directly or through a nested struct/array; the pinned C64 view pointer must not escape |
| `reuOwn T cannot be used as a trait value` | coercing a `reuOwn T` receiver to a trait value |
| `use of moved value X` / `X may have been moved` | an owner used after a move, or after a branch join or loop back edge that may have moved it |
| `cannot move X while it is borrowed` | moving an owner through a later argument or an inlined lambda body while a call borrows it |
| `Operator == is not defined for own values` / `Operator != is not defined for own values` | comparing two owners (including `own T?` with `own T?`) or a non-null `own T` with `null`; `own T? == null` and symmetric forms are allowed |
| `own T is not allowed in globals` / `own T is not allowed in non-inlined closures` / `own T is not allowed in non-inlined function types` / `own T is not allowed in an interrupt handler` / `own T is not allowed in volatile storage` / `own T is not allowed in array views` | an `own` (or owning struct/array) in an unsupported position |
| `own T arrays are only allowed as local variables or struct fields` | an owning array used as a parameter, return, trait method, or slice view |
| `Rc requires 1 type argument, got N` | `Rc` without a type argument or with more/less than one |
| `Rc<T> requires a struct type, not X` | `Rc` element is a scalar, trait, array, slice, or unresolved non-struct |
| `Rc<T>? is only allowed as a local variable, parameter, or return type` | nullable `Rc` in a struct field or array element |
| `Rc<T> field X must be var` / `Struct field X of Rc type cannot have an initialiser` | invalid Rc field declaration |
| `Rc<T> has no Drop impl` | an `Rc<T>` element struct with no visible `impl T : Drop` |
| `Rc<T> requires wolin.heapFree` / `Rc<T> requires wolin.rc runtime` | missing heap free or `__rcRetain`/`__rcRelease` from `wolin/heap.kt` |
| `Rc<T> is not allowed in globals` / `Rc<T> cannot have an explicit address` / `Rc<T> is not allowed in volatile storage` / `Rc<T> is not allowed in an interrupt handler` / `Rc<T> is not allowed in array views` / `Rc<T> arrays are only allowed as local variables or struct fields` / `Rc<T> is not allowed in non-inlined closures` / `Rc<T> is not allowed in non-inlined function types` / `Rc<T> is only allowed as a local variable, parameter, or return type` (extension receiver) | `Rc` in an unsupported storage or position |
| `Rc<T> cannot be used as a trait value` | coercing `Rc<T>` to a trait value |
| `Struct X contains itself through Rc` | a direct or mutual struct field cycle through `Rc` |
| `An Rc local declaration requires an initializer` | an `Rc<T>` or `Rc<T>?` local without `= ...` |
| `Rc<T> must be bound to a local variable` | an `Rc` temporary: member/method on a call, statement position, branch/loop tail, or `when` subject |
| `Rc<T> must come from a call or a variable` | a composed `if`/`when` Rc value or other non-call/non-variable Rc source |
| `cannot reassign X while it is borrowed` | assigning an `Rc<T>` local whose payload is borrowed by the current call |
| `rcFromUword is only available in package wolin` | user code calling the Rc bridge |
| `own T field X must be var` / `Struct field X of own type cannot have an initialiser` | invalid owner field declaration |
| `Struct X contains itself through own` | a direct or mutual ownership cycle (no finite inline cleanup) |
| `Cannot assign an owning array; assign elements instead` | whole-array assignment of an array containing owners |
| `Cannot move from val X` / `Cannot move from val field X` | moving an owner out of a `val` struct root or `val` field |
| `Nested own type is not allowed` / `own T cannot have an explicit address` | invalid owner type form (fixed/CPU addresses reject; `T^expr` borrow views are allowed) |
| `own T requires wolin.heapFree` | an `own T` program whose scope does not see the heap module's `heapFree` |
| `reuOwn T requires wolin.reu_heap` | a `reuOwn` program whose scope does not see `reuPinRead`, `reuPinWrite`, `reuUnpin`, and `reuFree` |
| `reuOwnFromUword is only available in package wolin` | user code calling the REU owner bridge |
| `ownFromUword is only available in package wolin` | user code calling the owner bridge |
| `heap allocation is not allowed in an interrupt handler` | direct or transitive call to a non-external function that reaches heap allocation, heap free, owner drop, or closure-environment allocation from an `interrupt fun`; indirect calls through function values or `uword` addresses are not analysed |
| `Borrow argument must be an owned variable, not a temporary owner` / `Borrow argument must be a variable, field, or array element` | a temporary owner or non-lvalue passed to a `T^` parameter; owner field/element lvalues are accepted |
| `Cannot pass val ... to mutable var view parameter` | a `val` struct root, `val` field, or read-only view passed to `var T^` for non-owner storage; a `val` owner binding or owner field/element is accepted |
