# Examples

Every file in `examples/`, complete. Each can also be fetched as it is, such as `{{site}}/examples/counter.krv`.

For a program of several files, with a library and a database, see [Your first project](project.md).

## shop.krv

The program that the front page starts with: one effect, a handler and a test. Begin here.

```korvai
{{examples/shop.krv}}
```

## self-service.krv

The shop when customers help themselves, all at once. They race for the last cup, and the property fails on purpose.

```korvai
{{examples/self-service.krv}}
```

## clerk.krv

The shop with a clerk, who is an actor and serves one customer at a time, and a supervisor who starts the clerk again. Its property holds.

```korvai
{{examples/clerk.krv}}
```

## counter.krv

A supervised counter. A crash restarts it, and callers keep the same `Ref`.

```korvai
{{examples/counter.krv}}
```

## state.krv

State and error recovery as library code.

```korvai
{{examples/state.krv}}
```

## booking.krv

Customers race for seats while payments fail, people give up and the seat keeper crashes. Its property finds no seat sold twice.

```korvai
{{examples/booking.krv}}
```

## fulfil.krv

Reads orders as CSV, asks a server about each, no more than 20 at a time, and writes a report as JSON. What is wrong with an order goes into the report. If there can be no report, the program ends with a message and a code for the script that has started it.

```korvai
{{examples/fulfil.krv}}
```

## orders-server.krv

A shop that takes orders over HTTP. The shop itself knows nothing of that, and the tests need no port.

```korvai
{{examples/orders-server.krv}}
```

## links.krv

Reads a file of links and asks the servers which do not work. The tests need neither the network nor a file. [Files, HTTP and databases](calling-java.md) takes it apart.

```korvai
{{examples/links.krv}}
```

## breaker.krv

An actor sends records to a server. While that is down, it puts them aside instead of asking for each one.

```korvai
{{examples/breaker.krv}}
```

## stock.krv

Keeps stock in a database through JDBC. To run it, give it the jar of one: `--class-path h2.jar`.

```korvai
{{examples/stock.krv}}
```

## race.krv

A planted race. Its property fails on purpose.

```korvai
{{examples/race.krv}}
```

## largest.krv

A planted bug in a function without effects. Its property makes up lists and fails on purpose.

```korvai
{{examples/largest.krv}}
```

## chat.krv

A chat room of actors. The network is an effect, so here it is a script.

```korvai
{{examples/chat.krv}}
```

## leader.krv

Leader election, tested through a network partition.

```korvai
{{examples/leader.krv}}
```

## cluster-chat.krv

A chat between terminals, or between machines.

```korvai
{{examples/cluster-chat.krv}}
```

## cluster-work.krv

Counts primes on every node, and repeats what a lost node had been given.

```korvai
{{examples/cluster-work.krv}}
```
