# Examples

Every file in `examples/`, complete. Each can also be fetched as it is, such as `{{site}}/examples/counter.weft`.

## counter.weft

A supervised counter. A crash restarts it, and callers keep the same `Ref`.

```weft
{{examples/counter.weft}}
```

## state.weft

State and error recovery as library code.

```weft
{{examples/state.weft}}
```

## race.weft

A planted race. Its property fails on purpose.

```weft
{{examples/race.weft}}
```

## chat.weft

A chat room of actors. The network is an effect, so here it is a script.

```weft
{{examples/chat.weft}}
```

## leader.weft

Leader election, tested through a network partition.

```weft
{{examples/leader.weft}}
```

## cluster-chat.weft

A chat between terminals, or between machines.

```weft
{{examples/cluster-chat.weft}}
```

## cluster-work.weft

Counts primes on every node, and repeats what a lost node had been given.

```weft
{{examples/cluster-work.weft}}
```
