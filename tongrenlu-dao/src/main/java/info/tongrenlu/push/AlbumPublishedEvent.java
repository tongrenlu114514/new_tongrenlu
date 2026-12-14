package info.tongrenlu.push;

import java.util.Date;

/**
 * 「专辑发布」事件。
 *
 * @param articleId     站内专辑 ID
 * @param title         专辑名
 * @param artist        艺术家 / 社团
 * @param coverUrl      封面图
 * @param cloudMusicId  网易云专辑 ID
 * @param publishDate   发布日期
 */
public record AlbumPublishedEvent(Long articleId, String title, String artist, String coverUrl,
                                  Long cloudMusicId, Date publishDate) {
}
