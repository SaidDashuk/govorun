<?php
declare(strict_types=1);

// Optional GitHub release webhook. This endpoint has no access to app projects or journals.
function gv_release(array $cfg,string $dir,string $event,string $body,string $signature,callable $send): string {
    if(strlen($cfg['secret']??'')<32 ||
        !hash_equals('sha256='.hash_hmac('sha256',$body,$cfg['secret']),$signature)) return 'denied';
    if($event==='ping') return 'pong';
    if($event!=='release') return 'ignored';
    $data=json_decode($body,true,32,JSON_THROW_ON_ERROR);
    $release=$data['release']??[];
    $repo=$data['repository']??[];
    $tag=$release['tag_name']??'';
    $id=$release['id']??null;
    if(($data['action']??null)!=='published' || ($release['draft']??true)!==false ||
        ($repo['private']??true)!==false || ($repo['id']??null)!==$cfg['repo_id'] ||
        ($repo['full_name']??'')!==$cfg['repo'] || !is_int($id) || $id<1 ||
        !is_string($tag) || !preg_match('/^v?[0-9][0-9a-zA-Z._+-]{0,78}$/D',$tag)) return 'ignored';

    $version=ltrim($tag,'v');
    $base='https://github.com/'.$cfg['repo'].'/releases/';
    $asset='Govorun-'.$version.'.apk';
    $buttons=[];
    foreach($release['assets']??[] as $file) {
        if(($file['name']??null)===$asset && ($file['state']??null)==='uploaded') {
            $buttons[]=[['text'=>'Скачать для Android · APK','url'=>$base.'download/'.$tag.'/'.$asset]];
            break;
        }
    }
    $buttons[]=[['text'=>'Что изменилось и все файлы','url'=>$base.'tag/'.$tag]];
    $text="Говорун · ".$version."\n".(empty($release['prerelease'])?'Опубликована новая версия.':'Опубликована тестовая версия.');
    if(count($buttons)>1) $text.="\nУстановите APK поверх предыдущей версии из этого репозитория.";
    $msg=['chat_id'=>$cfg['chat_id'],'text'=>$text,'reply_markup'=>['inline_keyboard'=>$buttons]];

    // Serialize duplicate deliveries and mark success only after Telegram confirms the destination.
    $receipt=fopen($dir.'/release-'.$id.'.json','c+b');
    if(!$receipt) throw new RuntimeException('storage');
    try {
        if(!flock($receipt,LOCK_EX)) throw new RuntimeException('lock');
        if(fstat($receipt)['size']>0) return 'duplicate';
        $message=$send($cfg,$msg);
        if(!is_int($message) || $message<1) throw new RuntimeException('missing receipt');
        $record=json_encode(['tag'=>$tag,'message_id'=>$message,'sent_at'=>time()],JSON_THROW_ON_ERROR);
        if(fwrite($receipt,$record)!==strlen($record) || !fflush($receipt)) throw new RuntimeException('receipt');
        return 'sent';
    } finally { fclose($receipt); }
}

function gv_release_telegram(array $cfg,array $msg): int {
    $ch=curl_init('https://api.telegram.org/bot'.$cfg['token'].'/sendMessage');
    curl_setopt_array($ch,[CURLOPT_POST=>true,CURLOPT_RETURNTRANSFER=>true,
        CURLOPT_CONNECTTIMEOUT=>3,CURLOPT_TIMEOUT=>7,CURLOPT_HTTPHEADER=>['Content-Type: application/json'],
        CURLOPT_POSTFIELDS=>json_encode($msg,JSON_THROW_ON_ERROR|JSON_UNESCAPED_UNICODE)]);
    $raw=curl_exec($ch);
    if(!is_string($raw) || curl_getinfo($ch,CURLINFO_RESPONSE_CODE)!==200) throw new RuntimeException('transport');
    $result=json_decode($raw,true,32,JSON_THROW_ON_ERROR);
    if(($result['ok']??null)!==true || ($result['result']['chat']['type']??null)!=='private' ||
        ($result['result']['chat']['id']??null)!==$cfg['chat_id']) throw new RuntimeException('recipient');
    return $result['result']['message_id'];
}

if(realpath($_SERVER['SCRIPT_FILENAME']??'')===__FILE__) {
    ini_set('display_errors','0');
    header('Content-Type: application/json; charset=utf-8');
    header('Cache-Control: no-store');
    header('X-Content-Type-Options: nosniff');
    if(($_SERVER['REQUEST_METHOD']??'')!=='POST') { http_response_code(405);exit; }
    if(!isset($_SERVER['HTTP_X_HUB_SIGNATURE_256'])) { http_response_code(403);exit; }
    $body=file_get_contents('php://input',false,null,0,1048577);
    if(!is_string($body) || strlen($body)>1048576) { http_response_code(413);exit; }
    try {
        $dir=getenv('GOVORUN_RELEASE_DIR') ?: dirname(__DIR__,4).'/.govorun';
        if(!is_file($dir.'/release.json')) { http_response_code(404);exit; }
        $cfg=json_decode(file_get_contents($dir.'/release.json'),true,8,JSON_THROW_ON_ERROR);
        $status=gv_release($cfg,$dir,$_SERVER['HTTP_X_GITHUB_EVENT']??'',$body,
            $_SERVER['HTTP_X_HUB_SIGNATURE_256'],'gv_release_telegram');
        if($status==='denied') http_response_code(403);
        echo json_encode(['status'=>$status]);
    } catch(Throwable $e) {
        http_response_code(502);
        echo '{"status":"failed"}';
    }
}
