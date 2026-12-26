import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Manjiemao"
    versionCode = 1
    contentWarning = ContentWarning.MIXED

    source {
        name = "漫界猫"
        lang = "zh"
        baseUrl = "https://www.manjiemao.com"
    }

    deeplink {
        host("manjiemao.com")
        host("www.manjiemao.com")
        path("/mc-..*")
    }
}
