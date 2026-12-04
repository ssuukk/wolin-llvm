# Struct fields, field initialisers, local arrays, nested access

## Intent

Remove four related limits in the struct implementation:

1. Struct fields are scalar-only.
2. A field cannot have an initialiser.
3. A local array needs a fixed address.
4. `a.b.c` cannot be emitted, because only a variable, an array element or
   `this` can be a struct base.

## Decisions

- **Field types.** A field is a scalar, another struct, or a one-dimensional
  array of a scalar or a struct. Arrays of arrays, traits and function
  pointers are still rejected. Layout stays packed and in declaration order.
- **Recursive layouts are rejected.** A struct cannot contain itself directly
  or through another struct: there is no fixed size to allocate.
- **Field initialisers.** A field may have an initialiser. It is a literal, a
  negated literal, or, for an array field, a list of those. It is not a
  general constant expression and cannot call a function or name a variable.
  A struct-typed field has no initialiser; its own field initialisers apply
  when the containing struct is initialised.
- **When initialisers run.** A declaration initialises its struct storage:
  a global in the file init function, a local at the declaration statement.
  Every element of an array of structs gets the defaults. Nested struct
  fields and array-of-struct fields are initialised recursively.
- **Local arrays.** A local array is stack storage: an `alloca` sized by the
  explicit count, or by the index type's domain when no count is written.
  A list or string initialiser is stored at the declaration, like a local
  fixed-address array. Arrays of structs are stack blobs and take no list
  initialiser.
- **Array fields are storage, not references.** `s.arr[i]` is valid;
  `s.arr = other` is rejected, because that would overwrite a pointer into
  inline storage.
- **Nested member access.** `a.b.c` and `a.arr[i].c` are lvalues and rvalues.
  A field of array type evaluates to its first-element address. A
  fixed-address root keeps nested field stores volatile.
- **`val` roots.** A field of a `val` struct cannot be assigned, incremented
  or decremented, including through nested access and array fields. A `val`
  array's elements stay writable.

## Non-goals

- Struct literals, struct assignment, struct parameters or returns.
- Struct array list initialisers.
- Bounds checks.
- Multidimensional array fields.

## Verification

- Sema: accepted nested and array fields, initialiser typing, recursive
  layout rejection, local arrays without addresses, array-field assignment
  rejection, nested `val` rejection.
- IR: offsets through nested fields, array-field base pointers, local stack
  array `alloca`s, default stores in the init function and at local
  declarations.
- VICE: global/local field defaults, nested structs, array fields, and a
  local array of structs.
