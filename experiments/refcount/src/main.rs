//! What a compiler from korvai to native code could emit, if it counted references instead of having a garbage
//! collector. Every value has the same uniform type, as in korvai's own runtime: nothing here uses what Rust knows
//! about the types. A function owns its arguments, and a count of one lets it use a cell again.

use std::time::Instant;

#[cfg(feature = "mimalloc")]
#[global_allocator]
static ALLOC: mimalloc::MiMalloc = mimalloc::MiMalloc;

macro_rules! runtime {
    ($module:ident, $rc:ident, $reuse:expr) => {
        #[allow(unused_imports)]
        mod $module {
            use std::hint::black_box;
            use std::sync::Arc;
            use std::rc::Rc;
            use Value::*;

            type Ptr<T> = $rc<T>;

            #[derive(Clone)]
            pub enum Value {
                Empty,
                Int(i64),
                /// `Cons(h, t)` or `Version(t, rest)`
                Pair(Ptr<[Value; 2]>),
                /// `Node(l, v, r)`
                Node(Ptr<[Value; 3]>),
                Fun(Ptr<Closure>),
            }

            /// Code and what it captures.
            pub struct Closure {
                code: fn(&[Value; 2], Value) -> Value,
                env: [Value; 2],
            }

            #[inline(always)]
            fn int(v: &Value) -> i64 {
                match v { Int(n) => *n, _ => unreachable!() }
            }
            fn add(a: i64, b: i64) -> i64 { a.checked_add(b).expect("overflow") }
            fn mul(a: i64, b: i64) -> i64 { a.checked_mul(b).expect("overflow") }

            fn call(f: &Value, x: Value) -> Value {
                match f { Fun(c) => (c.code)(&c.env, x), _ => unreachable!() }
            }

            /// Takes a cell apart. The cell itself comes back if nobody else has it, to be used again.
            #[inline(always)]
            fn open<const N: usize>(mut p: Ptr<[Value; N]>) -> ([Value; N], Option<Ptr<[Value; N]>>) {
                if let Some(f) = Ptr::get_mut(&mut p) {
                    let taken = std::mem::replace(f, [const { Empty }; N]);
                    return (taken, if $reuse { Some(p) } else { None });
                }
                ((*p).clone(), None)
            }

            #[inline(always)]
            fn cell<const N: usize>(old: Option<Ptr<[Value; N]>>, fields: [Value; N]) -> Ptr<[Value; N]> {
                match old {
                    Some(mut p) => {
                        *Ptr::get_mut(&mut p).unwrap() = fields;
                        p
                    }
                    None => Ptr::new(fields),
                }
            }

            fn next(x: i64) -> i64 { add(mul(x, 1103515245), 12345) % 2147483648 }

            fn insert(t: Value, v: i64) -> Value {
                match t {
                    Node(p) => {
                        let x = int(&p[1]);
                        if v == x { return Node(p) }
                        let ([l, x1, r], old) = open(p);
                        Node(cell(old, if v < x { [insert(l, v), x1, r] } else { [l, x1, insert(r, v)] }))
                    }
                    _ => Node(cell(None, [Empty, Int(v), Empty])),
                }
            }

            fn sum(t: &Value) -> i64 {
                match t { Node(p) => add(add(sum(&p[0]), int(&p[1])), sum(&p[2])), _ => 0 }
            }

            pub fn fill(mut t: Value, mut x: i64, n: i64) -> Value {
                for _ in 0..n {
                    t = insert(t, x);
                    x = next(x);
                }
                t
            }

            pub fn tree() -> i64 { sum(&fill(Empty, 42, 200_000)) }

            pub fn versions() -> i64 {
                let (mut t, mut x, mut acc) = (Empty, 42, Empty);
                for _ in 0..20_000 {
                    t = insert(t, x);
                    x = next(x);
                    acc = Pair(cell(None, [t.clone(), acc]));
                }
                drop(t);
                let mut s = 0;
                while let Pair(p) = acc {
                    let ([t, rest], _) = open(p);
                    if let Node(n) = &t { s = add(s, int(&n[1])) }
                    acc = rest;
                }
                s
            }

            fn range(n: i64) -> Value {
                let mut acc = Empty;
                for i in (1..=n).rev() { acc = Pair(cell(None, [Int(i), acc])) }
                acc
            }

            fn map_rev(mut xs: Value, f: Value) -> Value {
                let mut acc = Empty;
                while let Pair(p) = xs {
                    let ([h, t], old) = open(p);
                    acc = Pair(cell(old, [call(&f, h), acc]));
                    xs = t;
                }
                acc
            }

            fn keep_rev(mut xs: Value, p: Value) -> Value {
                let mut acc = Empty;
                while let Pair(c) = xs {
                    let ([h, t], old) = open(c);
                    if int(&call(&p, h.clone())) != 0 { acc = Pair(cell(old, [h, acc])) }
                    xs = t;
                }
                acc
            }

            fn total(mut xs: Value) -> i64 {
                let mut acc = 0;
                while let Pair(p) = xs {
                    let ([h, t], _) = open(p);
                    acc = add(acc, int(&h));
                    xs = t;
                }
                acc
            }

            fn fun(code: fn(&[Value; 2], Value) -> Value, env: [Value; 2]) -> Value {
                black_box(Fun(Ptr::new(Closure { code, env })))
            }

            pub fn lists() -> i64 {
                let mut acc = 0;
                for k in (1..=20).rev() {
                    let xs = map_rev(range(100_000), fun(|e, x| Int(add(mul(int(&x), 3), int(&e[0]))), [Int(k), Empty]));
                    acc = add(acc, total(keep_rev(xs, fun(|_, x| Int((int(&x) % 2 == 0) as i64), [Empty, Empty]))));
                }
                acc
            }

            pub fn closures() -> i64 {
                let mut acc = 0;
                for k in (1..=20_000).rev() {
                    let mut f = fun(|_, x| x, [Empty, Empty]);
                    for n in (1..=100).rev() {
                        f = fun(|e, x| Int(add(int(&call(&e[0], x)), int(&e[1]))), [f, Int(n)]);
                    }
                    acc = add(acc, int(&call(&f, Int(k))));
                }
                acc
            }
        }
    };
}

runtime!(count, Rc, false);
runtime!(reuse, Rc, true);
runtime!(atomic, Arc, true);

fn timed(name: &str, f: fn() -> i64) {
    let t = Instant::now();
    let r = f();
    println!("{name} {r} {:.1}ms", t.elapsed().as_secs_f64() * 1e3);
}

macro_rules! rounds {
    ($m:ident) => {
        for _ in 0..10 {
            timed("tree", $m::tree);
            timed("versions", $m::versions);
            timed("lists", $m::lists);
            timed("closures", $m::closures);
        }
    };
}

fn main() {
    // Freeing a long list or a deep closure recurses. A real runtime would need a loop for that.
    let run = || match std::env::args().nth(1).as_deref() {
        Some("count") => rounds!(count),
        Some("reuse") => rounds!(reuse),
        Some("atomic") => rounds!(atomic),
        Some("drop") => {
            for n in [100_000, 1_000_000] {
                let t = reuse::fill(reuse::Value::Empty, 42, n);
                let at = Instant::now();
                drop(t);
                println!("freeing a tree of {n} at once {:.1}ms", at.elapsed().as_secs_f64() * 1e3);
            }
        }
        _ => panic!("count, reuse, atomic or drop"),
    };
    std::thread::Builder::new().stack_size(256 << 20).spawn(run).unwrap().join().unwrap();
}
