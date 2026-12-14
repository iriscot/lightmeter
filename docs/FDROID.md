# F-Droid release handoff

The recipe in [fdroid/org.iriscot.lightmeter.yml](../fdroid/org.iriscot.lightmeter.yml) targets the public Git repository https://github.com/iriscot/lightmeter and tag `v1.5.0`. The app ID is `org.iriscot.lightmeter`, version code 8. This recipe uses the [manual build method](https://f-droid.org/en/docs/Build_Metadata_Reference/) and F-Droid signing.

## Before submitting

1. Review the MIT attribution, the included sources and the English listing in `fastlane/metadata/android/en-US`. Add real device screenshots under `images/phoneScreenshots` if available. Check the [inclusion policy](https://f-droid.org/en/docs/Inclusion_Policy/).
2. Follow [BUILD.md](BUILD.md). Test on hardware with root both granted and denied. Confirm that Meter works where an ambient sensor exists. Check RGB freeze, reference reset, two simultaneous peaks, IR re-entry, CSV export and both helper processes stopping.
3. Publish the contents of the project directory at the repository root with executable shell scripts. Exclude build outputs, local settings, signing keys and compiled helpers. Tag the reviewed commit `v1.5.0`. Check the tag is accessible without authentication.
4. Copy the recipe to `metadata/org.iriscot.lightmeter.yml` in a checkout of [fdroiddata](https://gitlab.com/fdroid/fdroiddata). Run the following from that checkout with the SDK toolchain installed.

```bash
fdroid lint org.iriscot.lightmeter
fdroid rewritemeta --list org.iriscot.lightmeter
fdroid build --test org.iriscot.lightmeter:8
sha256sum tmp/org.iriscot.lightmeter_8.apk
```

Compare the unsigned APK digest to [docs/release.sha256](release.sha256) in the app checkout. From that checkout, run `sha256sum -c docs/release.sha256` after building. If the local build environment lacks the SDK revision, install the pinned packages first. For fdroidserver 2.4.6, a fresh local workspace may need the app cloned into `build/org.iriscot.lightmeter` before the first test.

5. Submit the metadata through F-Droid's [packaging workflow](https://f-droid.org/en/docs/Submitting_to_F-Droid_Quick_Start_Guide/). Include the tag, test results and disclosure of optional root access, ARM64 helper programs and Xiaomi firmware requirements. The standard F-Droid signing flow does not require the test APK or its key.

## Future releases

Increase versionCode and update versionName in app/build.gradle. Update the About text, English changelog named after versionCode, release notes and recipe. Rebuild and record the fresh unsigned hash before tagging. Reproducibility here refers to rebuilding the unsigned package. F-Droid's separate [upstream signature verification](https://f-droid.org/en/docs/Reproducible_Builds/) requires an independently published signed release and additional metadata.

## Recipe decisions

The optional root prompt is disclosed in the store description and MaintainerNotes. Meter and compatible RGB sensors remain usable after denial. The [RequiresRoot field](https://f-droid.org/en/docs/Build_Metadata_Reference/#RequiresRoot) is for apps that need root to be usable. Lightmeter has no network permission or network service dependency.

F-Droid builds and signs one APK per version code. There is no upstream release signing certificate or signed distribution URL to pin. Leave Binaries and AllowedAPKSigningKeys unset for this workflow. Never pin the development certificate. The version code comes directly from app/build.gradle, so no VercodeOperation is needed.

The recipe selects the manual output explicitly. The Gradle project requires a separately installed compatible Gradle distribution and Android Gradle Plugin 8.7.3 from the repositories in settings.gradle. Its dependencies must be cached before offline development. The manual path has no Gradle dependency.
