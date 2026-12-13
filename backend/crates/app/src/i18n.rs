// SPDX-License-Identifier: AGPL-3.0-only

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Lang {
    #[default]
    En,
    Ru,
}

impl Lang {
    pub fn code(self) -> &'static str {
        match self {
            Lang::En => "en",
            Lang::Ru => "ru",
        }
    }

    pub fn from_accept_language(header: &str) -> Lang {
        let mut ranges: Vec<(f32, Option<Lang>)> = header
            .split(',')
            .filter_map(|range| {
                let mut parts = range.split(';');
                let tag = parts.next()?.trim();
                let quality = parts
                    .filter_map(|param| param.trim().strip_prefix("q="))
                    .find_map(|q| q.trim().parse::<f32>().ok())
                    .unwrap_or(1.0);

                (!tag.is_empty() && quality > 0.0).then(|| (quality, Lang::from_tag(tag)))
            })
            .collect();

        ranges.sort_by(|a, b| b.0.total_cmp(&a.0));
        ranges.into_iter().find_map(|(_, lang)| lang).unwrap_or_default()
    }

    fn from_tag(tag: &str) -> Option<Lang> {
        let primary = tag.split(['-', '_']).next()?;
        if primary.eq_ignore_ascii_case("ru") {
            Some(Lang::Ru)
        } else if primary.eq_ignore_ascii_case("en") {
            Some(Lang::En)
        } else {
            None
        }
    }
}

pub fn localize(template: &str, args: &[String], lang: Lang) -> String {
    let text = match lang {
        Lang::Ru => russian(template).unwrap_or(template),
        Lang::En => template,
    };
    format_template(text, args)
}

pub fn format_template(template: &str, args: &[String]) -> String {
    let mut text = template.to_owned();
    for (index, arg) in args.iter().enumerate() {
        text = text.replace(&format!("{{{index}}}"), arg);
    }
    text
}

fn russian(template: &str) -> Option<&'static str> {
    Some(match template {
        "Invalid playback state." => "Не удалось обновить состояние воспроизведения.",
        "Invalid audiobook progress." => "Некорректная позиция воспроизведения аудиокниги.",
        "Audiobooks are disabled." => "Аудиокниги выключены.",
        "Chapter {0}" => "Глава {0}",
        "Audiobook not found." => "Аудиокнига не найдена.",
        "Audiobook chapter not found." => "Глава аудиокниги не найдена.",
        "Audiobook cover not found." => "Обложка аудиокниги не найдена.",
        "Audiobook audio file not found." => "Аудиофайл книги не найден.",
        "Invalid audiobook details." => "Некорректные данные аудиокниги.",
        "The audiobook files have changed. Wait for the catalog to refresh and try again." => {
            "Файлы аудиокниги изменились. Дождитесь обновления каталога и попробуйте ещё раз."
        }
        "The server needs write access to delete the audiobook." => {
            "Для удаления аудиокниги серверу требуется доступ на запись."
        }
        "Invalid audiobook upload." => "Некорректный запрос на загрузку аудиокниги.",
        "Invalid audiobook chapter file: {0}." => "Некорректный файл главы: {0}.",
        "An audiobook can have at most {0} chapters." => "В аудиокниге может быть не более {0} глав.",
        "Audiobook chapter names must be unique: {0}." => "Имена файлов глав должны быть уникальными: {0}.",
        "Choose at least one audiobook chapter." => "Выберите хотя бы один файл главы.",
        "Some audiobook chapters could not be read." => "Не удалось прочитать некоторые главы аудиокниги.",
        "Could not read audiobook chapter: {0}." => "Не удалось прочитать главу аудиокниги: {0}.",
        "An audiobook already uses this upload ID." => "Этот идентификатор загрузки уже используется.",
        "The audiobook exceeds the 2 GB upload limit." => "Размер аудиокниги превышает лимит в 2 ГБ.",
        "Enter a title of at most {0} characters." => "Введите название длиной до {0} символов.",
        "Enter a year between {0} and {1}." => "Введите год от {0} до {1}.",
        "Choose whether to replace or remove the cover." => "Выберите одно действие с обложкой: заменить или удалить.",
        "Enter at most {0} characters." => "Введите не более {0} символов.",
        "Invalid playback command." => "Недопустимая команда воспроизведения.",
        "Invalid deviceId." => "Недопустимый идентификатор устройства.",
        "Too many connected playback devices." => "Подключено слишком много устройств воспроизведения.",
        "Playback device disconnected." => "Устройство воспроизведения отключилось.",
        "Playback device is offline." => "Устройство воспроизведения не в сети.",
        "Playback device is not responding." => {
            "Устройство воспроизведения не отвечает. Проверьте соединение или выберите другое устройство."
        }
        "Playback device could not apply the command." => {
            "Не удалось выполнить действие на устройстве воспроизведения."
        }
        "The playback queue changed. Try again." => "Очередь воспроизведения изменилась. Повторите действие.",
        "Playback command expired." => "Истекло время ожидания команды воспроизведения.",
        "Playback command is no longer available." => "Команда воспроизведения больше недоступна.",
        "Command ID was already used." => "Эта команда воспроизведения уже отправлялась.",
        "Too many playback commands." => {
            "Слишком много команд воспроизведения. Дождитесь выполнения предыдущих действий."
        }
        "The requested resource was not found." => "Не найдено.",
        "Invalid credentials." => "Нужно войти заново.",
        "Access denied." => "Нет доступа.",
        "An unexpected error occurred." => "Что-то пошло не так.",
        "One or more validation errors occurred." => "Запрос заполнен неверно.",

        "Invalid username or password." => "Неверное имя пользователя или пароль.",
        "This account has been deactivated." => "Учётная запись отключена.",
        "Too many attempts. Try again in {0} s." => "Слишком много попыток. Повторите через {0} с.",
        "Cross-site requests are not allowed." => "Запросы с чужих сайтов запрещены.",
        "A pause lasts from 1 to {0} days." => "Пауза длится от 1 до {0} дней.",
        "An invitation lasts from 1 to {0} days." => "Приглашение действует от 1 до {0} дней.",
        "The invitation was not found or has already been used." => "Приглашение не найдено или уже использовано.",
        "The invitation link is invalid or has expired." => "Ссылка-приглашение неверна или истекла.",
        "Use 5–20 characters for the username: lower-case letters, digits, . - _" => {
            "Имя пользователя — 5–20 символов: строчные латинские буквы, цифры, . - _"
        }
        "The password must contain at least 8 characters and at most 72 UTF-8 bytes." => {
            "Пароль должен содержать не меньше 8 символов и не больше 72 байт UTF-8."
        }
        "The current password is not correct." => "Текущий пароль неверный.",
        "Missing refresh token." => "Нужно войти заново.",
        "Refresh token is invalid or expired." => "Нужно войти заново.",
        "User not found." => "Пользователь не найден.",
        "A user with that username already exists." => "Пользователь с таким именем уже есть.",

        "Track not found." => "Трек не найден.",
        "Album not found." => "Альбом не найден.",
        "Artist not found." => "Исполнитель не найден.",
        "Genre not found." => "Жанр не найден.",
        "Playlist not found." => "Плейлист не найден.",
        "The playlist name must contain 1 to 200 characters." => {
            "Название плейлиста должно содержать от 1 до 200 символов."
        }
        "The playlist description must not exceed 1000 characters." => {
            "Описание плейлиста не должно превышать 1000 символов."
        }
        "The track is not in this playlist." => "Этого трека нет в плейлисте.",
        "At least one track id is required." => "Не выбрано ни одного трека.",
        "No tracks were selected." => "Не выбрано ни одного трека.",
        "At most {0} tracks can be looked up at once." => "За раз можно запросить не больше {0} треков.",
        "An artist named \"{0}\" already exists." => "Исполнитель «{0}» уже есть.",
        "\"{0}\" already exists for that artist." => "У этого исполнителя уже есть «{0}».",
        "The waveform is not ready yet." => "Волна трека ещё не готова.",

        "This album has no cover art" => "У альбома нет обложки.",
        "This track has no cover art." => "У трека нет обложки.",
        "This playlist has no cover art." => "У плейлиста нет обложки.",
        "This artist has no photo." => "У исполнителя нет фото.",
        "The image file is missing from storage." => "Файл картинки пропал из хранилища.",
        "No image was provided." => "Картинка не выбрана.",
        "Only JPEG, PNG and WebP images are accepted." => "Подходят только JPEG, PNG и WebP.",
        "Only .jpg, .png and .webp files are accepted." => "Подходят только файлы .jpg, .png и .webp.",
        "That file could not be read as an image." => "Этот файл не читается как картинка.",
        "That image has too many pixels to process." => "Картинка слишком большая.",

        "The file is empty." => "Файл пустой.",
        "The file contains no audio stream." => "В файле нет звука.",
        "The file exceeds the {0} MB limit." => "Файл больше {0} МБ.",
        "The file exceeds the {0} MB upload limit." => "Файл больше {0} МБ.",
        "Only {0} files are supported." => "Подходят только файлы {0}.",
        "The file is not a readable {0} file." => "Файл {0} не читается.",
        "The file is not a {0} file despite its name." => "Это не {0}, хотя так назван.",
        "The uploaded file could not be read back." => "Загруженный файл не читается.",
        "The file could not be read." => "Не удалось прочитать файл.",
        "The file changed while it was being read." => "Файл изменился во время чтения.",
        "The file is waiting for another scan." => "После ошибки файл ожидает повторной проверки.",
        "The file now has the same content as another track." => "Теперь содержимое файла совпадает с другим треком.",
        "The file could not be processed." => "Файл не удалось обработать.",
        "Music file maintenance failed. Check the server log." => {
            "Не удалось обработать музыкальные файлы. Проверьте журнал сервера."
        }
        "Artwork and lyrics could not be exported. Check write permissions and the server log." => {
            "Не удалось сохранить обложку и текст рядом с музыкой. Проверьте права записи и журнал сервера."
        }
        "The file could not be renamed. Check folder write permissions and the server log." => {
            "Не удалось переименовать файл. Проверьте права записи в папку и журнал сервера."
        }
        "This file is already in the library." => "Этот файл уже есть в библиотеке.",

        "The audio file for this track is missing from storage." => "Аудиофайл трека пропал из хранилища.",
        "HLS asset not found." => "Поток не найден.",
        "Original is not an HLS quality cap." => "Исходное качество не ограничивает поток.",
        "A deviceId is required." => "Не указано устройство.",
        "The index must point into the queue." => "Такого места в очереди нет.",
        "Repeat must be off, all or one." => "Неизвестный режим повтора.",
        "Another device holds playback." => "Музыка сейчас играет на другом устройстве.",
        "Nothing is playing on another device." => "На других устройствах ничего не играет.",
        "The tracks that were playing are gone." => "Треков, которые играли, больше нет.",
        "A play is only recorded after {0} seconds of listening." => "Прослушивание засчитывается после {0} с.",

        "Radio limit must be between 1 and {0}." => "Радио берёт от 1 до {0} треков.",
        "Days must be between 1 and {0}." => "Период — от 1 до {0} дней.",
        "Unknown audio quality." => "Неизвестное качество звука.",
        "The offline export exceeds the server size limit." => {
            "Размер данных для офлайн-синхронизации превышает лимит сервера."
        }
        "The time zone name is not valid." => "Неверный часовой пояс.",
        "Unknown time zone '{0}'." => "Неизвестный часовой пояс «{0}».",

        "Select at least two tracks." => "Выберите хотя бы два трека.",
        "Select the tracks to remove." => "Выберите треки, которые убрать.",

        "Add a Yandex Music token in the settings first." => "Сначала добавьте токен Яндекс Музыки в настройках.",
        "Invalid VK Music upload." => "Некорректная загрузка из VK Музыки.",
        "The VK Music upload is too large." => "Загрузка из VK Музыки слишком большая.",
        "The VK Music file exceeds the 24 MB upload limit." => "Файл из VK Музыки превышает лимит в 24 МБ.",
        "The VK Music track has invalid title or artist information." => {
            "У трека VK Музыки некорректное название или имя исполнителя."
        }
        "Could not read the audio from VK Music." => "Не удалось прочитать аудио из VK Музыки.",
        "The Yandex Music token is too long." => "Токен Яндекс Музыки слишком длинный.",
        "Yandex Music rejected the token." => "Яндекс Музыка не приняла токен.",
        "Yandex Music did not answer ({0})." => "Яндекс Музыка не ответила ({0}).",
        "Unknown import source." => "Непонятно, что импортировать.",
        "This import is already running." => "Этот импорт уже идёт.",
        "Import not found." => "Импорт не найден.",
        "Nothing to import here." => "Здесь нечего импортировать.",
        "Enter a Yandex Music playlist link." => "Вставьте ссылку на плейлист Яндекс Музыки.",
        "Yandex Music returned an incomplete playlist. Try importing it again." => {
            "Яндекс Музыка вернула неполный плейлист. Попробуйте импортировать его снова."
        }
        "No tracks were available to add to the playlist." => "В плейлисте нет треков, доступных для добавления.",
        "This track is not available on Yandex Music." => "Трек недоступен в Яндекс Музыке.",
        "Yandex Music did not give a download link for this track." => "Яндекс Музыка не дала ссылку на этот трек.",
        "Yandex Music offered only {0}, which Caimack does not store." => {
            "Яндекс Музыка отдаёт только {0}, а Caimack такое не хранит."
        }
        "The FLAC stream could not be unpacked." => "Не удалось распаковать FLAC.",
        "The import failed." => "Импорт не удался.",

        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accept_language_picks_highest_supported_quality() {
        assert_eq!(Lang::from_accept_language("de-DE, en;q=0.5, ru-RU;q=0.8"), Lang::Ru);
    }

    #[test]
    fn accept_language_falls_back_to_english() {
        assert_eq!(Lang::from_accept_language("de, fr;q=0.9"), Lang::En);
    }

    #[test]
    fn accept_language_ignores_zero_quality() {
        assert_eq!(Lang::from_accept_language("ru;q=0, en;q=0.1"), Lang::En);
    }

    #[test]
    fn localize_substitutes_arguments_in_translation() {
        let text = localize("The file exceeds the {0} MB limit.", &["200".to_owned()], Lang::Ru);
        assert_eq!(text, "Файл больше 200 МБ.");
    }

    #[test]
    fn localize_keeps_english_without_translation() {
        assert_eq!(localize("Something new.", &[], Lang::Ru), "Something new.");
    }
}
