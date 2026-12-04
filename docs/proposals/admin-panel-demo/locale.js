"use strict";

const russian = {
  "Enter demo profile": "Войти в демо профиль",
  "Saving language…": "Сохраняем язык…",
  "Could not save the language. Try again.": "Не удалось сохранить язык. Попробуй ещё раз.",
  "Code block": "Блок кода",
  Chat: "Чат",
  "New chat": "Новый чат",
  "Stop reply": "Остановить ответ",
  "Stopping…": "Останавливаем…",
  "Message…": "Сообщение…",
  Message: "Сообщение",
  "Send message": "Отправить сообщение",
  "Save provider key": "Сохранить ключ провайдера",
  "Delete provider key": "Удалить ключ провайдера",
  "Later scripted messages come from the selected template.": "Остальные автоответы берутся из выбранного шаблона.",
  "Open the list and choose a scenario to see the conversation before the first model call.": "Открой список и выбери сценарий, чтобы увидеть диалог до первого вызова модели.",
  "Run a scenario on the selected model. Reply yourself or turn on scripted replies.": "Запусти сценарий на выбранной модели. Отвечай сам или включи автоответы.",
  "Use Chat to choose a model, send your own message and inspect the response and usage.": "В чате выбери модель, отправь свой запрос и посмотри ответ и расход токенов.",
  "Statistics compares recorded scenario runs by model. Filter by scenario to compare the same task.": "В статистике собраны запуски по моделям. Выбери сценарий, чтобы сравнить результаты на одной задаче.",
  "Send a message to see its execution details here.": "Отправь сообщение, чтобы увидеть детали выполнения.",
  "Budget report": "Отчёт по бюджету",
  "Calculate a budget, save it in the sandbox, then find the report by its contents.": "Посчитать бюджет, сохранить его в песочнице и найти отчёт по содержимому.",
  "The budget report requires Calculator, NewFile and SearchFileContent.": "Для отчёта по бюджету нужны Calculator, NewFile и SearchFileContent.",
  "Search and delivery depend on the stand's integrations.": "Поиск и доставка зависят от интеграций стенда.",
  "Conversation events and requests to client tools. Server tool calls are recorded separately.": "События диалога и запросы к инструментам клиента. Вызовы серверных инструментов записываются отдельно.",
  Skills: "Навыки",
  "Installed skills": "Установленные навыки",
  "Loading skills…": "Загрузка навыков…",
  "No skills installed.": "Навыки не установлены.",
  "Could not load installed skills.": "Не удалось загрузить список навыков.",
  "External models": "Внешние модели",
  "Add connection": "Добавить подключение",
  "Model connection": "Подключение модели",
  "API base URL": "Базовый URL API",
  "Model ID": "ID модели",
  "Disable thinking": "Отключить режим рассуждения",
  Cancel: "Отмена",
  "Souz must be restarted.": "Требуется перезапуск Союза.",
  "The access check may use your balance.": "Проверка доступа может расходовать баланс.",
  "Check connection": "Проверить подключение",
  Connect: "Подключить",
  "Check the connection again before saving.": "Проверь подключение ещё раз перед сохранением.",
  "Check access": "Проверить доступ",
  "Edit connection": "Изменить подключение",
  "Delete this connection?": "Удалить подключение?",
  "Checking access…": "Проверяем доступ…",
  "Saving connection…": "Сохраняем подключение…",
  "Connection saved.": "Подключение сохранено.",
  "Removal saved.": "Удаление сохранено.",
  "Removal pending": "Ожидает удаления",
  "Model responded.": "Модель ответила на проверочный запрос.",
  "Connection request failed.": "Запрос к панели не удался.",
  "Enter the API base URL without /chat/completions, query parameters or credentials.": "Укажи базовый URL API без /chat/completions, параметров и учётных данных.",
  "Enter a model ID without spaces.": "Укажи ID модели без пробелов.",
  "Enter the provider API key.": "Укажи API-ключ провайдера.",
  "The provider rejected the API key (401).": "Провайдер отклонил API-ключ (401).",
  "The provider denied access to the model (403).": "Провайдер запретил доступ к модели (403).",
  "Insufficient balance or spending limit reached.": "Недостаточно средств или исчерпан лимит расходов.",
  "Model or route not found. Check the model ID and the API base URL.": "Модель или маршрут не найдены. Проверь ID модели и базовый URL API.",
  "The provider rate limit was reached. Try again later.": "Провайдер ограничил частоту запросов. Повтори позже.",
  "The provider is temporarily unavailable.": "Провайдер временно недоступен.",
  "The provider did not answer in time.": "Провайдер не ответил за отведённое время.",
  "Could not connect to the API.": "Не удалось подключиться к указанному API.",
  "The provider rejected the request. Check the model ID and parameters.": "Провайдер отклонил запрос. Проверь ID модели и параметры.",
  "The response did not match OpenAI Chat Completions.": "Ответ не соответствует формату OpenAI Chat Completions.",
  "Connections are managed by the server configuration.": "Подключения управляются конфигурацией сервера.",
  "Connections are temporarily unavailable. Try again shortly.": "Подключения временно недоступны. Повтори чуть позже.",
  "Connection not found.": "Подключение не найдено.",
  "The connection limit has been reached.": "Достигнут лимит подключений.",
  "The previous configuration is still active.": "Союз не смог загрузить новую конфигурацию и вернулся к предыдущей.",
  General: "Общее",
  User: "Пользователь",
  Agent: "Агент",
  "Settings categories": "Категории настроек",
  "Language and theme are saved in this browser.": "Язык интерфейса и тема сохраняются в этом браузере.",
  "Language is saved for the selected user. Theme is saved in this browser.": "Язык интерфейса сохраняется для выбранного пользователя. Тема сохраняется в этом браузере.",
  "User ID": "ID пользователя",
  Temperature: "Температура",
  "Request timeout (ms)": "Таймаут запроса (мс)",
  "Tool call examples": "Примеры вызова инструментов",
  "Enabled tools": "Доступные агенту инструменты",
  "Select all": "Выбрать все",
  "Clear selection": "Снять выбор",
  "No tools available.": "Инструменты недоступны.",
  "MCP servers": "Серверы MCP",
  "No MCP servers.": "Серверы MCP не добавлены.",
  "Add server": "Добавить сервер",
  "Server ID": "ID сервера",
  Description: "Описание",
  Enabled: "Включён",
  "Server IDs must be unique.": "ID серверов должны быть уникальными.",
  "Tool events": "События инструментов",
  Streaming: "Стриминг",
  Messages: "Сообщения",
  "Tool events are disabled on the server. This setting takes effect once they are enabled in the server configuration.": "События инструментов выключены на сервере. Настройка вступит в силу после их включения в конфигурации сервера.",
  "Streaming is disabled on the server. This setting takes effect once it is enabled in the server configuration.": "Стриминг выключен на сервере. Настройка вступит в силу после его включения в конфигурации сервера.",
  On: "Вкл.",
  Off: "Выкл.",
  "Narrate steps": "Сообщать о шагах",
  "Intermediate messages": "Промежуточные сообщения",
  "Primary model": "Основная модель",
  "Unavailable models": "Недоступные модели",
  Unavailable: "Недоступно",
  None: "Не выбрано",
  "Loading models…": "Загрузка моделей…",
  "Provider keys": "Ключи провайдеров",
  Provider: "Провайдер",
  "API key": "API-ключ",
  Save: "Сохранить",
  "Discard changes": "Сбросить изменения",
  "Save or discard settings before switching users.": "Сохрани или сбрось изменения перед сменой пользователя.",
  "Review the highlighted field.": "Проверь выделенное поле.",
  "Unsaved changes": "Есть несохранённые изменения",
  Delete: "Удалить",
  Create: "Создать",
  "Remove this user's key for the selected provider?": "Удалить ключ выбранного провайдера у этого пользователя?",
  "Key saved.": "Ключ сохранён.",
  "Key removed.": "Ключ удалён.",
  "Could not load provider keys.": "Не удалось загрузить список ключей.",
  "Could not change the key.": "Не удалось изменить ключ.",
  "Key configured": "Ключ сохранён",
  "No key saved": "Ключ не добавлен",
  "This version of Souz needs a non-empty prompt to replace a saved one.": "Эта версия Союза позволяет заменить сохранённый промпт только непустым текстом.",
  "Test user": "Тестовый пользователь",
  Name: "Имя",
  "Agent locale": "Локаль агента",
  "Time zone": "Часовой пояс",
  "System prompt": "Системный промпт",
  "Save user settings": "Сохранить настройки пользователя",
  "Settings saved.": "Настройки сохранены.",
  "Could not save settings.": "Не удалось сохранить настройки.",
  "Could not connect to Souz.": "Не удалось подключиться к Союзу.",
  "Finish or stop active runs before switching testers.": "Заверши или останови активные запуски перед сменой пользователя.",
  "Run scenario": "Запустить сценарий",
  "Execution failed": "Ошибка выполнения",
  "Client tool unavailable": "Инструмент устройства недоступен",
  "A device tool was unavailable because this run has no connected device.": "Инструмент устройства недоступен. К этому запуску не подключено устройство.",
  "The panel is connected. This run has no device tool for the requested action.": "Панель подключена. В этом запуске нет инструмента устройства для запрошенного действия.",
  "Execution started": "Выполнение началось",
  "Message saved": "Сообщение сохранено",
  "Tool call started": "Вызван инструмент",
  "Tool call finished": "Инструмент завершил работу",
  "Tool call failed": "Ошибка инструмента",
  "Usage by turn": "Токены по репликам",
  "Souz reports usage per turn.": "Союз сообщает расход за каждую реплику.",
  "Usage has not been reported yet.": "Данные о токенах пока не поступили.",
  "No automatic check for this live scenario.": "Для этого живого сценария пока нет автоматической проверки.",
  "Real runs from this browser. Usage is reported by Souz.": "Реальные запуски из этого браузера. Расход токенов сообщает Союз.",
  Theme: "Тема",
  Light: "Светлая",
  Dark: "Тёмная",
  Soyuz: "Союз",
  "Choose scenario": "Выбрать сценарий",
  Reply: "Ответить",
  "Reply…": "Ответить…",
  "Insert scripted reply": "Вставить готовую реплику",
  "Run details": "Разбор запуска",
  "Run timeline. Events in this demo are simulated.": "Ход текущего запуска. В демо события имитируются.",
  "Run parameters": "Параметры запуска",
  "Run the scenario to see its details here.": "Запусти сценарий, чтобы увидеть ход выполнения.",
  "Settings captured when this run started.": "Настройки, с которыми начался этот запуск.",
  Souz: "Союз",
  "Simple scenarios": "Простые",
  "Compound scenarios": "Составные",
  "Scenario type": "Тип сценария",
  "Scenario sequence": "Последовательность сценариев",
  "Budget search": "Поиск по бюджету",
  "Train timetable": "Поезда в Рыбинск",
  "Theatre listings": "Спектакли в Москве",
  "Select five physicians near Novoslobodskaya, narrow the search to 2,500 RUB and request both links.":
    "Найти пять терапевтов у Новослободской, повторить поиск с бюджетом 2500 ₽ и запросить обе ссылки.",
  "Compare two trains to Rybinsk and request the afternoon departure.":
    "Сравнить два поезда в Рыбинск и запросить ссылку на рейс после полудня.",
  "Compare two Moscow performances and request the 19:30 show.":
    "Сравнить два московских спектакля и запросить ссылку на постановку в 19:30.",
  "Your message": "Твоя реплика",
  Step: "Шаг",
  "Step started": "Начало шага",
  "Step completed": "Шаг завершён",
  "Add step": "Добавить шаг",
  "Move up": "Поднять",
  "Move down": "Опустить",
  "Remove step": "Удалить шаг",
  "Search results": "Результаты поиска",
  "Links prepared": "Подготовлены ссылки для отправки",
  "Links in chat": "Ссылки добавлены в чат",
  "Each step meets its check": "Результаты шагов в заданном порядке",
  "Requested links match the result": "Запрошенные ссылки совпадают с подготовленными",
  Delivery: "Доставка ссылок",
  "This chat": "В этот чат",
  "Stand hook URL": "Адрес хука стенда",
  "Hook bearer token (this tab)": "Токен хука (на время вкладки)",
  "Recipient chat link (optional)": "Ссылка на чат получателя (необязательно)",
  "Use a link to a chat on the selected messenger.": "Укажи ссылку на чат в выбранном мессенджере.",
  "Open recipient chat": "Открыть чат получателя",
  "Use a delivery hook for your linked chat. The bot is connected on the stand. An empty address keeps links here.":
    "Укажи хук стенда, настроенный на привязанный чат. Токен бота хранится у бота. С пустым адресом ссылки появятся в переписке здесь.",
  "Use an HTTPS hook URL without credentials or query parameters.":
    "Нужен HTTPS-адрес вида /hooks/имя без логина и параметров. Ссылки пока придут сюда.",
  "Hook accepted": "Стенд принял запрос",
  "Sending…": "Отправляется…",
  "Send via stand hook": "Отправить через стенд",
  Receipt: "Квитанция",
  "Check delivery in the destination chat.": "Доставку можно проверить в чате получателя.",
  "Select this hook in Settings to send.": "Для отправки выбери этот хук в настройках.",
  "No receipt. Check the address, token and stand CORS settings.":
    "Квитанция не получена. Проверь адрес, токен и разрешение CORS на стенде.",
  "+ Scenario": "+ Сценарий",
  "Edit copy": "Изменить копию",
  "Save scenario": "Сохранить сценарий",
  "The copy uses the selected template’s actions and check.":
    "В копии сохранятся действия и проверка выбранного шаблона.",
  "Personal scenarios are available in this tab only.": "Личные сценарии доступны только в этой вкладке.",
  "Enter a value.": "Заполни поле.",
  "Enter a budget from 1 to 1,000,000 RUB.": "Введи бюджет от 1 до 1 000 000 ₽.",
  "Scenario check": "Проверка сценария",
  "Check result": "Проверить результат",
  "Check this batch": "Проверить серию",
  "Player opened the requested title": "Тестовый плеер открыл выбранный фильм.",
  "Inbox received all and only the eligible links": "После согласия в ящик пришли только подходящие ссылки. При отказе отправок нет.",
  "Reply contains the requested reference": "Агент записал и повторил контрольное слово с тем же регистром.",
  "Compare runs the same scripted input on each demo model using simulated timings.":
    "В серии каждая демомодель получает одни и те же реплики. Время серии и ответы моделей имитируются.",
  "Conversation before launch": "Диалог до запуска",
  "Starting request": "Стартовый запрос",
  "Run a conversation": "Запусти диалог",
  "Start the demo and reply in Russian, or enable scripted replies. The run records the conversation and each model call.":
    "Включи автоответы или отвечай агенту по-русски. В запуске сохраняются переписка и метрики каждого вызова модели.",
  "Make a personal copy": "Создай свой сценарий",
  "Choose a template, name your scenario and edit the first message and scripted reply.":
    "Выбери шаблон, дай копии имя и измени первое сообщение и автоответ.",
  "Reopen a run": "Вернись к запуску",
  "History keeps completed and stopped runs. Open one to inspect its messages, measurements and settings.":
    "В истории сохраняются завершённые и остановленные запуски. Открой любой, чтобы увидеть диалог, метрики и настройки.",
  "Compare the same scenarios across three demo models. Check the results when you want a success rate.":
    "Прогони одни и те же сценарии на трёх демомоделях. Нажми «Проверить серию», чтобы увидеть долю успешных запусков.",
  "Movie night": "Кино на вечер",
  "Find a physician": "Поиск врача",
  "Quick conversation": "Короткий диалог",
  "Choose a scenario": "Выбор сценария",
  "Agent task": "Задача агента",
  "First message": "Первое сообщение",
  "Run demo": "Запустить демо",
  "Run again": "Запустить снова",
  "Repeat run": "Повторить запуск",
  "Back to scenario": "К сценарию",
  "Completed and stopped runs will appear here.":
    "Здесь появятся завершённые и остановленные запуски.",
  "Run history is available in this tab only.":
    "История запусков доступна только в этой вкладке.",
  "Stopped before the first LLM call.": "Запуск остановлен до первого вызова LLM.",
  "Replaying scripted reply": "Подставляется ответ по сценарию",
  "Run completed": "Запуск завершён",
  "Demo run metrics": "Метрики демозапуска",
  "Elapsed including waits": "Время с учётом ожидания",
  "Total tokens": "Всего токенов",
  "Estimated cost": "Расчётная стоимость",
  "Scripted replies": "Автоответы",
  "Your reply needed": "Нужен твой ответ",
  "Enter a reply.": "Введи ответ.",
  "Finish without sending": "Завершить без отправки",
  "Received by test inbox": "Получено в тестовом ящике",
  "Opened on test player": "Открыто на тестовом плеере",
  "Recorded reference word": "Записанное контрольное слово",
  "Test inbox": "Тестовый ящик",
  "No booking links were sent.": "Ссылки на запись не отправлены.",
  "Find physicians within the user's budget and send booking links when asked.":
    "Подобрать врачей в пределах бюджета и отправить ссылки на запись, когда пользователь об этом попросит.",
  "Ask which film the user wants to watch and open that version on the test player.":
    "Уточнить, какой фильм хочет посмотреть пользователь, и открыть выбранную версию на тестовом плеере.",
  "Ask for a reference word and repeat it exactly, including capitalization.":
    "Попросить у пользователя контрольное слово и повторить его, сохранив написание и регистр.",
  "+ New scenario…": "+ Новый сценарий…",
  "Demo stand": "Демостенд",
  Models: "Модели",
  History: "История",
  Tour: "Обзор",
  Configuration: "Настройки",
  Model: "Модель",
  "Stand default": "По умолчанию на стенде",
  "Fixture behavior": "Поведение симулятора",
  "Recorded responses": "Записанные ответы",
  "Correct response": "Верный ответ",
  "Mismatched response": "Ответ с ошибкой",
  Tools: "Инструменты",
  "Developer message": "Инструкция разработчика",
  "User message": "Сообщение пользователя",
  Variables: "Переменные",
  Grader: "Критерий оценки",
  "Simulated outputs use fixture data. Each run saves its prompt and model.":
    "Ответы берутся из тестовых данных. Промпт и модель сохраняются для каждого запуска.",
  Examples: "Примеры",
  "+ Add row": "+ Добавить строку",
  Grade: "Оценить",
  Verdict: "Оценка",
  "▷ Run dataset": "▷ Запустить набор",
  Input: "Вход",
  Expected: "Ожидание",
  "Observed output": "Результат",
  Feedback: "Комментарий",
  "Model statistics": "Статистика моделей",
  "Back to examples": "К примерам",
  Scenario: "Сценарий",
  Runs: "Запуски",
  "Compare 3 models": "Сравнить 3 модели",
  "Illustrative USD rates per million tokens":
    "Демонстрационные цены в USD за миллион токенов",
  "New scenario": "Новый сценарий",
  "Scenario name": "Название сценария",
  "Start from": "Шаблон",
  "Copy the examples and grader, then edit the prompt and rows in your own scenario.":
    "В личную копию попадут примеры и критерий оценки. Промпт и строки можно изменить.",
  "Create scenario": "Создать сценарий",
  "Skip tour": "Пропустить",
  Back: "Назад",
  Next: "Далее",
  Done: "Готово",
  "Add example": "Добавить пример",
  "Scripted user reply": "Заданная реплика пользователя",
  "Expected output": "Ожидаемый результат",
  "Run history": "История запусков",
  "Scenario dataset": "Набор сценария",
  "Prompt configuration": "Настройки промпта",
  "Filter examples": "Фильтр примеров",
  "Dataset examples": "Примеры набора",
  "Example inspector": "Разбор примера",
  "Sortable model statistics": "Статистика моделей с сортировкой",
  Close: "Закрыть",
  "Close history": "Закрыть историю",
  "Interface language": "Язык интерфейса",
  "Personal workspace": "Личное пространство",
  "Workspace settings": "Настройки рабочего пространства",
  Settings: "Настройки",
  Statistics: "Статистика",
  "Model ranking": "Рейтинг моделей",
  "Workspace navigation": "Разделы рабочего пространства",
  "For new runs": "Для новых запусков",
  "Use starter": "Вернуть стартовый",
  "Choose a .zip archive.": "Выбери архив в формате ZIP.",
  "Models and MCP are simulated. Only the ZIP filename is saved.":
    "Модели и MCP работают в деморежиме. Для набора навыков сохраняется только имя ZIP-архива.",
  "Settings are available in this tab only.": "Настройки доступны только в этой вкладке.",
  "Open Alex in a new tab": "Открыть Alex в новой вкладке",
  "Open Sam in a new tab": "Открыть Sam в новой вкладке",
  "Test environment": "Тестовое окружение",
  "Skill bundle": "Архив навыков",
  "Choose ZIP": "Выбрать ZIP",
  "MCP profile": "Профиль MCP",
  "Stand fixtures": "Тестовые сервисы стенда",
  "Isolated fixtures": "Изолированные тестовые сервисы",
  "Demo settings. Only the archive name is saved.":
    "Демонастройки. Сохраняется только имя архива.",
  "Your workspace": "Личное пространство",
  "Choose a sample profile to try scenarios and keep your own settings and runs in this browser.":
    "Выбери демо-профиль, чтобы попробовать сценарии. Твои настройки и запуски сохранятся в этом браузере.",
  "Enter the demo as": "Выбери демо-профиль",
  "To try both profiles side by side, open a second tab and choose the other person.":
    "Чтобы попробовать оба профиля одновременно, открой вторую вкладку и выбери другого пользователя.",
  "Starter bundle": "Стартовый набор",
  "Not run": "Без запуска",
  Queued: "В очереди",
  Running: "Выполняется",
  "Needs reply": "Ждёт ответа",
  Stopped: "Остановлен",
  Ungraded: "Без оценки",
  "✓ Passed": "✓ Пройден",
  "× Failed": "× Ошибка",
  "Stop run": "Остановить",
  "No graded examples": "Пока нет оценок",
  "All examples": "Все примеры",
  Failed: "С ошибкой",
  "No failed examples.": "Примеров с ошибкой нет.",
  Result: "Результат",
  Conversation: "Диалог",
  Trace: "События",
  "LLM calls": "Вызовы LLM",
  "Run configuration": "Настройки запуска",
  "Reviewer feedback": "Комментарий проверяющего",
  "Add feedback": "Оставить комментарий",
  "Send reply": "Ответить",
  "Send booking links": "Отправить ссылки на запись",
  "Run this example to inspect it.": "Запусти пример, чтобы увидеть результат.",
  "Saved run": "Сохранённый запуск",
  Example: "Пример",
  "Edit row": "Изменить строку",
  "Run example": "Запустить пример",
  "Interactive run": "Запустить с диалогом",
  Stop: "Остановить",
  "Close inspector": "Закрыть разбор",
  "Edit example": "Изменить пример",
  "Save changes": "Сохранить",
  "Expected booking links (one fixture URL per line)":
    "Ожидаемые ссылки на запись (по одному тестовому URL в строке)",
  "Reply with a film title": "Название фильма в ответе",
  "Appointment budget in RUB": "Бюджет приёма в рублях",
  "Reference word": "Контрольное слово",
  "Eligible booking links": "Ссылки на подходящие приёмы",
  "Exact playback title": "Точное совпадение названия фильма",
  "Reference word match": "Совпадение контрольного слова",
  "No deliveries": "Отправок нет",
  You: "Вы",
  "Scenario started": "Сценарий запущен",
  "Initial physician search": "Первичный поиск врачей",
  "Agent asked for input": "Агент запросил уточнение",
  "Delivery requested": "Пользователь запросил отправку",
  "Delivery declined": "Пользователь отказался от отправки",
  "Reply received": "Получен ответ",
  "Search repeated with budget": "Повторный поиск с учётом бюджета",
  "Open film on test player": "Открытие фильма на плеере",
  "Deliver booking links": "Отправка ссылок на запись",
  "Record reply": "Запись ответа",
  "Execution completed": "Выполнение завершено",
  "Run stopped": "Запуск остановлен",
  "Simulated fixture": "Симуляция",
  "Unavailable for this older run.": "Для этого запуска данные не сохранились.",
  "Per-call measurements were not recorded for this run.":
    "Для этого запуска нет метрик по вызовам.",
  "Waiting for the first simulated LLM call.":
    "Ожидается первый тестовый вызов LLM.",
  Call: "Вызов",
  Turn: "Реплика",
  Purpose: "Задача",
  Latency: "Задержка",
  "Cached input": "Из кеша",
  Output: "Выход",
  "Est. USD": "Оценка, USD",
  Status: "Статус",
  Scenarios: "Сценарии",
  Success: "Успех",
  "Avg call": "Вызов, сред.",
  "Median run": "Запуск, медиана",
  "Avg tokens / run": "Токены / запуск",
  "Avg USD / run": "USD / запуск",
  "No runs match these filters.": "По этим фильтрам запусков нет.",
  "Browser history · Simulated results and prices. Success = passed / graded attempts. Ungraded and stopped runs count toward Runs. Per-run averages use completed runs with measurements.":
    "История профиля в этом браузере. Результаты и цены демонстрационные. Успех — доля успешных среди оценённых. Число запусков включает остановленные и ещё не оценённые. Средние рассчитаны по завершённым запускам с метриками.",
  "All scenarios": "Все сценарии",
  "All time": "За всё время",
  "Sample matched batch": "Пример сравнения",
  "Demo profile": "Демо-профиль",
  "Choose or create a scenario": "Выбери или создай сценарий",
  "Choose a dataset here. Select + New scenario to copy a starter, give it a name, and keep your own prompts and examples.":
    "Здесь можно выбрать готовый набор. Пункт «+ Новый сценарий» создаёт личную копию для своих промптов и примеров.",
  "Add a test case": "Добавь пример",
  "Set the request, scripted reply, and expected result. Selecting a row lets you edit it or inspect a run.":
    "Задай запрос, реплику пользователя и ожидаемый результат. Щёлкни строку, чтобы изменить пример или разобрать запуск.",
  "Run and grade": "Запусти и оцени",
  "Run dataset replays the examples. Use Grade to score the outputs, then select Failed to inspect a mismatch.":
    "Нажми «Запустить набор», затем «Оценить». Фильтр «С ошибкой» покажет примеры, в которых ожидание и результат разошлись.",
  "Compare models": "Сравни модели",
  "Models shows success rates, latency, token use, and estimated cost. For individual calls, open an example and select LLM calls.":
    "Во вкладке «Модели» собраны доля успеха, время ответа, токены и стоимость. Детали по каждому вызову есть внутри примера на вкладке «Вызовы LLM».",
  "Clarify request": "Уточнение запроса",
  "Refine search": "Уточнение поиска",
  "Select action": "Выбор действия",
  "Compose answer": "Подготовка ответа",
  Unreported: "Не указана",
  ok: "Успешно",
  "Run elapsed": "Время запуска",
  "Summed LLM time": "Сумма времени LLM",
  Estimated: "Стоимость",
  "Simulated calls · Cached tokens are part of input. Estimates use the saved illustrative rate card":
    "Тестовые вызовы. Кешированные токены входят во входные. Стоимость рассчитана по сохранённому демотарифу",
  graded: "оценено",
  logged: "с метриками",
  priced: "с ценой",
  ms: "мс",
  unknown: "неизвестно",
  "A run keeps a snapshot of these settings.":
    "Каждый запуск сохраняет копию этих настроек.",
  "Legacy settings unavailable": "Настройки не записаны",
};

function preference(area, key) {
  try {
    return window[area].getItem(key);
  } catch {
    return null;
  }
}
function remember(area, key, value) {
  try {
    window[area].setItem(key, value);
  } catch {
    /* In-memory UI stays usable. */
  }
}
const demoActorKey = "souz.lab.actor";
const liveOwner = document.documentElement.dataset.localOwner;
const demoLanguageKey = "souz.lab.language";
const savedActor = preference("sessionStorage", demoActorKey);
const linkedActor = document.documentElement.hasAttribute("data-workspace-preview")
  ? new URLSearchParams(location.search).get("profile") : null;
const demoActor = liveOwner ? "live-" + liveOwner : ["alex", "sam"].includes(linkedActor)
  ? linkedActor : savedActor === "sam" ? "sam" : "alex";
if (linkedActor === demoActor && savedActor !== demoActor)
  remember("sessionStorage", demoActorKey, demoActor);
const savedLanguage = preference("localStorage", demoLanguageKey);
let language = ["en", "ru"].includes(savedLanguage)
  ? savedLanguage
  : navigator.language.startsWith("ru")
    ? "ru"
    : "en";
const t = (label) =>
  language === "ru" && Object.hasOwn(russian, label) ? russian[label] : label;
const modelLabels = new Map();
const modelLabel = (model) => modelLabels.get(model) ?? t(model);
const shownScenario = (id) =>
  workspace.books[id]?.base ? scenarios[id].name : t(scenarios[id].name);
const locale = () => (language === "ru" ? "ru-RU" : "en-US");
const duration = (ms) =>
  Number.isFinite(ms)
    ? (ms / 1000).toLocaleString(locale(), {
        minimumFractionDigits: 1,
        maximumFractionDigits: 1,
      }) + (language === "ru" ? " с" : "s")
    : "—";

// Capture just the shell before the app inserts any scenario data.
const shellLabels = [];
const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
while (walker.nextNode()) {
  const node = walker.currentNode;
  let label = node.data.trim().replace(/\s+/g, " ");
  if (!Object.hasOwn(russian, label)) continue;
  if (node.parentElement.matches("th") && label === "Grade") label = "Verdict";
  shellLabels.push(() => {
    if (node.isConnected)
      node.data = label === "Verdict" && language === "en" ? "Grade" : t(label);
  });
}
for (const element of document.querySelectorAll("[aria-label], [title]")) {
  for (const name of ["aria-label", "title"]) {
    const label = element.getAttribute(name);
    if (label) shellLabels.push(() => element.setAttribute(name, t(label)));
  }
}
function applyLanguage() {
  document.documentElement.lang = language;
  shellLabels.forEach((render) => render());
  document
    .querySelectorAll("[data-lang]")
    .forEach((b) =>
      b.setAttribute("aria-pressed", String(b.dataset.lang === language)),
    );
}
applyLanguage();
