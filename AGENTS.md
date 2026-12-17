# Vasitos/umamo — Agent & Fork Guide

This repository is the **`Vasitos/umamo`** fork of [`umamoorg/umamo`](https://github.com/umamoorg/umamo)
(currently tracking upstream `v0.6.0+`), adding headless CLI commands required by
[**`Vasitos/umamo-connector`**](https://github.com/Vasitos/umamo-connector) and
[**`Vasitos/Kiku-Vtuber`**](https://github.com/Vasitos/Kiku-Vtuber).

## Fork-Specific CLI Commands (DO NOT DROP ON UPSTREAM REBASE)

All custom commands live under `app/cli/src/jvmMain/kotlin/org/umamo/cli/`:

- `RenderPosesCommand.kt` (`render-poses`): HD CPU rasterizer using
  `CpuDeformationEvaluator` with premultiplied mipmap pyramids, bilinear sampling,
  full Live2D clipping masks (`maskedBy` / `invertMask`), blend modes
  (`Additive`, `Multiply`), `--crop=full|upper|shoulders`, `--metrics-out=<json>`
  (world-space & screen-space drawable bounds for `uc qa-matrix`), and
  `--hide-parts=PartA,PartB`.
- `ExportUmaCommand.kt` (`export-uma`): compiles `.uma` → `.moc3` + textures.
- `PackUmaCommand.kt` (`pack-uma`): packs `.moc3` / `.model3.json` → `.uma`.
- `LocalPositionsKeepingRestCommand.kt` & `MeshRegenerationCommand.kt`: rest-preserving
  drawable mesh utilities.

Always verify after any upstream merge/rebase with JDK 21:

```bash
export JAVA_HOME=~/.local/jdks/jdk-21*
./gradlew :cli:compileKotlinJvm
```

## Required Companion Skills (MANDATORY)

Before modifying `render-poses`, deformer evaluation, or running Live2D anatomy
QA, agents MUST have the companion skills from **`Vasitos/Kiku-Vtuber/.agents/skills/`**
available:

- `live2d-vtuber-anatomy-rigging`
- `live2d-pose-qa-diagnostics`

Symlink them into `~/.agents/skills/` and `umamo/.agents/skills/` on any new machine:

```bash
mkdir -p ~/.agents/skills .agents/skills
for s in live2d-vtuber-anatomy-rigging live2d-pose-qa-diagnostics; do
  ln -sfn /path/to/Kiku-Vtuber/.agents/skills/$s ~/.agents/skills/$s
  ln -sfn /path/to/Kiku-Vtuber/.agents/skills/$s .agents/skills/$s
done
```
