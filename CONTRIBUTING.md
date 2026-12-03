# Contributing

Thanks for helping improve the RevFox Android SDK. Bug reports, ideas and pull requests are all welcome.

## License of contributions

By opening a pull request you agree that your contribution is licensed under this repository's
[MIT license](LICENSE), like the rest of the SDK. There is nothing to sign. Contributing on behalf
of an employer? Make sure you are allowed to.

## Making a change

- For anything larger than a small fix, open an issue first so we can agree on the approach.
- Keep pull requests focused on one change, and include tests where it makes sense.
- Check that everything builds and passes before you push:

```bash
./gradlew :revfox:testDebugUnitTest
```

## Releasing

Pushing a tag such as `v0.1.0` publishes `dev.revfox:revfox-android` to Maven Central through
[.github/workflows/publish.yml](.github/workflows/publish.yml). Set `version` in
`revfox/build.gradle.kts` first; the workflow refuses a tag that doesn't match it.

```bash
git tag v0.1.0 && git push origin v0.1.0
```

It needs these repository secrets: `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD` (a user
token from [central.sonatype.com](https://central.sonatype.com)), and `SIGNING_KEY`,
`SIGNING_KEY_ID` and `SIGNING_KEY_PASSWORD` (the GPG key that signs the artifacts).
