package dev.orchard.nursery.qemu;

/** Lends the package-private cloud-init fragment to the e2e suite, so it tests the files the product writes. */
public final class WoodshedMirrorFiles {

    private WoodshedMirrorFiles() {}

    public static String writeFiles(String url, String registries) {
        return WoodshedCloudInit.writeFiles(url, registries);
    }
}
