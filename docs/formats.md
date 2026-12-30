# Checks and dates

What comes after [rules on records](rules.md): ready-made helpers for `where`, and types for dates. The checks are there, the dates are still a plan.

```korvai
value Email(text: String) where text.isEmail else "not an email address"
value Sku(text: String) where text.matches("[A-Z]{2}-[0-9]{4}")

record Booking(email: Email, from: Date, to: Date)
  where from < to else "ends before it starts"
```

`{"email": "a@b.c", "from": "2026-12-30", "to": "2027-01-02"}` is a `Booking`, and `"2026-02-30"` is a problem with its place, as everything else that is wrong.

## Checks

Ordinary functions. `where` does not change for them, and they work everywhere else too.

| | |
| --- | --- |
| `text.matches("[A-Z]{2}-[0-9]{4}")` | Whether all of the text has this form |
| `text.isEmail` | As browsers check `<input type="email">`. Only a message to it shows whether an address exists |
| `text.isUrl` | A whole `http` or `https` URL with a host |
| `text.isUuid` | `8-4-4-4-12` hexadecimal digits, in any case |
| `text.toLower`, `text.toUpper` | The same in every country, so never with the rules for Turkish |

- **A pattern takes time in proportion to the text.** The engine of Java can take hours for 40 characters that somebody has chosen well, and checks are for what
  strangers send. So `matches` has an engine of its own, which reads each character once. It leaves out what cannot be done that way: references to
  earlier groups, and looking ahead or back.
- **What there is:** characters, `.`, `[a-z]`, `[^a-z]`, `\d`, `\w`, `\s`, groups, `|`, `?`, `*`, `+` and `{2,5}`.
  In a string of a program, `\d` is written `"\\d"`.
- **`^` and `$` are mistakes,** as all of the text has to match in any case.
- **A pattern that makes no sense does not compile** if it is written in the program. One that is made at run time is a panic.

## Later: dates

```korvai
record Date(year: Int, month: Int, day: Int)              // in the prelude, with the rule that there is such a day
record Time(hour: Int, minute: Int, second: Int = 0, nano: Int = 0)
value Instant(sinceEpoch: Duration)                       // a moment, wherever one is
```

They are records with rules like those of a program, so nothing about them is new:

| | |
| --- | --- |
| `Date(2026, 12, 30)` | Constants, so it cannot fail. `Date(2026, 2, 30)` does not compile |
| `Date(year, month, day)` | Performs `Fail[Invalid]` |
| `date.year`, `Date(2026, m, _)` in `match` | As for every record |
| `from < to`, `dates.sort` | The earlier one first. Records of a program have no order |
| `"2026-12-30".toDate`, `date.toString` | ISO 8601, and an `Option` if it may be wrong. `toTime` and `toInstant` too |
| `"12/30/2026".toDate("MM/dd/yyyy")`, `date.format("MM/dd/yyyy")` | Any other form, with numbers only: names of months need a language |
| `date.plusDays(3)`, `plusMonths(1)`, `date.daysUntil(other)`, `date.weekday` | |
| `Instant(Clock.now())`, `instant + 2.hours` | A deterministic run has its own time |
| `instant.toDate("Europe/Paris")`, `date.at(time, "Europe/Paris")` | The zone is always written, as the one of the computer would be a surprise |

In JSON they are texts as in ISO 8601. An `Instant` is read with any offset and written in UTC.

## Not in this round

**`read` and `write`** for a type, which was planned at first. They are two functions that have to agree, and nothing would notice if they do not, for
something that few programs need. `where` with a helper does most of it: a `value UsDate(text: String) where text.toDate("MM/dd/yyyy") != None`, and a function that makes a
`Date` of it. If programs need more, the first thing to try is one pattern for both directions, `value UsDate(date: Date) format "MM/dd/yyyy"`.
