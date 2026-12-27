# Stepper

A number you move in fixed steps, such as the wastegate duty of the next run.

**You provide** the value with its unit, the step, and the range.

- A minus key and a plus key (32 by 30px) inside a `mxt-control-edge` pill, with the value between them in mono (`output`). Keys are `tq-text-2` and take `mxt-control-hover` on hover.
- It lives in a WriteBand when the write depends on one number, and the button's label follows it: at 30 % the button reads "Write 30 % run to R6".
- A key stops at the end of the range (disabled) instead of wrapping.
- For a value the user types (injector size, the top of an axis) use an input in a FieldList.
