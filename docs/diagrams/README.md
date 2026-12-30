# Architecture diagrams

The diagrams of the [architecture documents](../architecture.md) as text, in [FMC block diagram](http://www.fmc-modeling.org/) notation: angular nodes act, rounded nodes hold data, small circles are channels, and the R points from who asks to who answers.

Each diagram is a pair: `<name>.fmc.dot` is the source, `<name>.svg` is drawn from it. Edit the source, never the SVG.

| Diagram | Used in |
| --- | --- |
| [Helix 6 Stack (AWS)](helix-6-stack-aws.svg) | [architecture.md](../architecture.md) |
| [Helix 5 Stack (AWS)](helix-5-stack-aws.svg) | [architecture-v5.md](../architecture-v5.md) |
| [Franklin 4 Stack (AWS)](franklin-4-stack-aws.svg) | [architecture-v4.md](../architecture-v4.md) |
| [Franklin 4 Stack (Cloudflare)](franklin-4-stack-cloudflare.svg) | [architecture.md](../architecture.md), [architecture-v5.md](../architecture-v5.md), [architecture-v4.md](../architecture-v4.md) |
| [Helix 3 Stack](helix-3-stack.svg) | [architecture-v3.md](../architecture-v3.md) |
| [Helix 2 Stack](helix-2-stack.svg) | [architecture-v2.md](../architecture-v2.md) |
| [Operational Telemetry](operational-telemetry.svg) | [architecture.md](../architecture.md), [architecture-v5.md](../architecture-v5.md) |

## Change a diagram

The sources are [Graphviz DOT](https://graphviz.org/doc/info/lang.html) with a few extra attributes, drawn by the [bb-fmc](https://github.com/ai-ecoverse/bb-fmc) plugin for bb:

```sh
bb fmc check docs/diagrams/helix-6-stack-aws.fmc.dot --source workspace
bb fmc render docs/diagrams/helix-6-stack-aws.fmc.dot --source workspace --theme auto
```

- `at="x,y,width,height"` is the place of a node or frame in px; x and y are its middle. The lines find their own way.
- `a -> store` writes, `[dir=back]` reads, `[dir=both]` does both. `[dir=none]` leads to a channel.
- `lhead=cluster_x` and `ltail=cluster_x` end or start a line at a whole frame.
- `--theme auto` follows the reader's light or dark setting. Don't embed fonts.

## What is still in OmniGraffle

Helix DNS and Helix Monitoring are in [Helix Architecture.graffle](../Helix%20Architecture.graffle), as they aren't FMC block diagrams. The sheets of the diagrams above are no longer the source.
