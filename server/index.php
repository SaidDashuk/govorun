<?php
declare(strict_types=1);
$repo='https://github.com/SaidDashuk/govorun';
$analytics=dirname(__DIR__).'/system/analytics/';
$views=[
    ['console','Группы','Пульт с выбранной группой операторов'],
    ['people','Абоненты','Выбор участника для личного разговора'],
    ['projects','Проект','Выбор типа нового проекта']
];
?>
<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Говорун — интерком для съёмочной группы</title>
<meta name="description" content="Голосовая связь для режиссёра, операторов и команды на площадке. Группы, личный канал и общий вызов на смартфоне.">
<meta name="theme-color" content="#0a1015">
<meta property="og:title" content="Говорун · Связь на съёмочной площадке">
<meta property="og:image" content="https://caid.ru/govorun/assets/console.png">
<link rel="canonical" href="https://caid.ru/govorun/">
<link rel="icon" type="image/svg+xml" href="assets/govorun.svg">
<link rel="stylesheet" href="assets/site.css">
<?php if (is_file($analytics.'head.php')) require $analytics.'head.php'; ?>
</head>
<body>
<header class="wrap">
  <a class="wordmark" href="./"><img src="assets/govorun.svg" width="42" height="42" alt="">ГОВОРУН</a>
  <nav aria-label="Главное"><a href="#start">Как пользоваться</a><a href="<?= $repo ?>">GitHub ↗</a></nav>
</header>
<main class="wrap">
  <section class="hero">
    <div class="pitch">
      <div class="tag"><i></i> Интерком для съёмочных групп</div>
      <h1>На связи<br>вся <em>смена.</em></h1>
      <p>Передавайте команды оператору, группе или всей команде. Голос работает в общей сети Wi-Fi даже без интернета. Вернётся интернет — «Говорун» синхронизирует переписку и настройки проекта.</p>
      <div class="buttons"><a class="btn" href="<?= $repo ?>/releases">Скачать для Android ↓</a><a class="text" href="#iphone">Версия для iPhone</a></div>
      <small>Открытый исходный код · Apache 2.0 · Альфа-версия</small>
    </div>
    <div class="demo" role="group" aria-label="Экраны Android с демонстрационными данными">
      <div class="viewfinder">
      <?php foreach ($views as $i=>[$id,$caption,$alt]): ?>
        <input id="<?= $id ?>" type="radio" name="screen" <?= $i===0?'checked':'' ?>>
        <label for="<?= $id ?>"><?= $caption ?></label>
        <div class="screen"><img width="1236" height="2676" src="assets/<?= $id ?>.png" alt="<?= $alt ?>" <?= $i===0?'fetchpriority="high"':'loading="lazy"' ?>></div>
      <?php endforeach; ?>
      </div>
      <small>Интерфейс Android · пример проекта</small>
    </div>
  </section>
  <section class="how" id="start">
    <div class="tag">Начало работы</div>
    <h2>От проекта до первой команды</h2>
    <ol>
      <li><b>01</b><h3>Создайте проект</h3><p>Выберите «Киногруппа», «Съёмка мероприятия» или «Своя группа». В последнем варианте вы сами определите роли и состав групп.</p></li>
      <li><b>02</b><h3>Покажите QR-код</h3><p>Участник сканирует код и отправляет заявку. Администратор проверяет имя, подтверждает вход и назначает права.</p></li>
      <li><b>03</b><h3>Нажмите «Интерком»</h3><p>Выберите адресата. Удерживайте кнопку, пока говорите. Для свободных рук проведите вверх и нажмите ещё раз, когда закончите.</p></li>
    </ol>
  </section>
  <section class="details" id="iphone">
    <h2>Перед съёмкой</h2>
    <details open><summary>Как установить на смартфон?</summary><p>Для голосовой связи обновите всю команду до версии 0.3. Для Android скачайте APK из <a href="<?= $repo ?>/releases">раздела релизов</a>. Для iPhone доступны <a href="<?= $repo ?>/blob/main/docs/BUILD.md">исходный код и инструкция по сборке в Xcode</a>. Архив Simulator предназначен только для симулятора на Mac. Для установки на iPhone требуется подпись Apple.</p></details>
    <details><summary>Можно работать без интернета?</summary><p>Да, если точка Wi-Fi разрешает прямой обмен между устройствами. Разрешите доступ к локальной сети и держите приложение открытым. В гостиничной или гостевой сети соединение между телефонами может быть заблокировано.</p></details>
    <details><summary>Кто услышит команду «Все»?</summary><p>Все доступные участники, которым вы вправе передавать голос напрямую или через группы. Участника, состоящего в нескольких группах, приложение учитывает один раз.</p></details>
    <details><summary>Как написать тому, кто ушёл с площадки?</summary><p>Выберите абонента и откройте чат справа от кнопки «Интерком». Когда у отправителя появится связь с сервером, сообщение попадёт в очередь получателя. Тот получит его при следующей синхронизации. Вложения передаются автоматически по Wi-Fi. Ручной запуск может расходовать мобильный трафик.</p></details>
    <details><summary>Можно использовать свой сервер?</summary><p>В настройках откройте раздел сервера синхронизации, укажите адрес HTTPS и проверьте соединение. Существующие проекты сохраняют адрес из приглашения. <a href="<?= $repo ?>/blob/main/docs/RELAY.md">Инструкция для администратора</a>.</p></details>
  </section>
</main>
<footer class="wrap"><span>Разработка Саида Нигматулина</span><a href="<?= $repo ?>/blob/main/legal/public/privacy.txt">Конфиденциальность</a><a href="<?= $repo ?>/tree/main/legal/public">Документы</a></footer>
<?php if (is_file($analytics.'body.php')) require $analytics.'body.php'; ?>
</body>
</html>
