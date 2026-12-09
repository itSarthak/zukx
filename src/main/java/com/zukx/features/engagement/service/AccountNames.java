package com.zukx.features.engagement.service;

/**
 * The name other readers see. It comes from the Google profile name and falls back to "Reader"; the
 * email, or any part of it, is never used.
 */
public final class AccountNames {
  public static final String FALLBACK = "Reader";

  private AccountNames() {}

  /**
   * SQL expression for the profile image the public media route will serve for the account row
   * aliased as {@code alias}, or NULL. Any account's image is public unless the account is private,
   * the same rule {@code MediaEligibility} applies, so a client is never handed an asset id that
   * would answer 404.
   */
  public static String avatarAssetId(String alias) {
    return "CASE WHEN "
        + alias
        + ".visibility_code = 1 THEN "
        + alias
        + ".profile_image_asset_id END";
  }

  /** SQL expression for the public display name of the author row aliased as {@code alias}. */
  public static String displayName(String alias) {
    return "coalesce(nullif(btrim("
        + alias
        + ".display_name), ''), nullif(btrim(concat_ws(' ', "
        + alias
        + ".first_name, "
        + alias
        + ".last_name)), ''), '"
        + FALLBACK
        + "')";
  }
}
