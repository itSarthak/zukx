package com.zukx.features.engagement.service;

import java.util.UUID;

/** Stable avatar tone (0 to 5) for an account: the low 64 bits of its UUID modulo six. */
public final class AvatarTone {
  public static final int COUNT = 6;

  private AvatarTone() {}

  public static int of(UUID account) {
    return (int) Long.remainderUnsigned(account.getLeastSignificantBits(), COUNT);
  }

  /**
   * A stable non-negative number the client maps onto its bundled illustrations, so an account
   * without a public picture (private, or none set) always shows the same one. It is derived from
   * the other half of the UUID than {@link #of} and reveals nothing beyond it.
   */
  public static Integer seedUnless(UUID publicAsset, UUID account) {
    return publicAsset == null ? (int) (account.getMostSignificantBits() >>> 33) : null;
  }
}
