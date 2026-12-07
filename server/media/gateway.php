<?php
declare(strict_types=1);
use Workerman\Worker;
use Workerman\Timer;
use Workerman\Connection\TcpConnection;

require __DIR__.'/vendor/autoload.php';
function b64(string $s): string { return rtrim(strtr(base64_encode($s),'+/','-_'),'='); }

function authorize(string $ticket, string $public): array {
    if (strlen($ticket)>65000 || substr_count($ticket,'.')!==1) return [];
    [$data,$signature]=explode('.',$ticket);
    if (openssl_verify($data, base64_decode(strtr($signature,'-_','+/'),true) ?: '',$public,OPENSSL_ALGO_SHA256)!==1) return [];
    $grant=json_decode(base64_decode(strtr($data,'-_','+/')),true);
    if (!is_array($grant) || ($grant['exp']??0)<time() || $grant['exp']>time()+150 || !preg_match('/^[0-9a-f]{64}$/D',$grant['sub']??'')) return [];
    return $grant;
}

function media(array $grant): array {
    $scope=$grant['scope']??'';
    $sub=$grant['sub'];
    $domain=getenv('RTC_PUBLIC') ?: getenv('RTC_DOMAIN');
    if (!preg_match('/^[0-9a-f]{64}$/D',$scope)) return ['ready'=>true];
    $user=(time()+1800).':'.$sub;
    $ice=['urls'=>["stun:$domain:3478","turn:$domain:3478?transport=udp","turn:$domain:3478?transport=tcp","turns:$domain:5349?transport=tcp"],
        'user'=>$user,'credential'=>base64_encode(hash_hmac('sha1',$user,getenv('TURN_SECRET'),true))];
    if ($domain!==getenv('RTC_DOMAIN')) array_pop($ice['urls']);
    $claims=['iss'=>getenv('LIVEKIT_KEY'),'sub'=>$sub,'nbf'=>time()-10,'exp'=>time()+180,
        'video'=>['roomJoin'=>true,'room'=>$scope,'canPublish'=>true,'canPublishSources'=>['microphone'],
            'canSubscribe'=>true,'canPublishData'=>false,'canUpdateOwnMetadata'=>false]];
    $jwt=b64('{"alg":"HS256","typ":"JWT"}').'.'.b64(json_encode($claims));
    $jwt.='.'.b64(hash_hmac('sha256',$jwt,getenv('LIVEKIT_SECRET'),true));
    return ['ready'=>true,'ice'=>$ice,'media'=>['url'=>"wss://$domain",'token'=>$jwt,'room'=>$scope]];
}

$public=file_get_contents('/etc/govorun/authority.pem');
if (!openssl_pkey_get_public($public)) throw new RuntimeException('Missing public authority');
$devices=$used=$seen=$owners=[];
TcpConnection::$defaultMaxPackageSize=65536;
$server=new Worker('websocket://0.0.0.0:8092');
$server->name='govorun-events';
$server->onConnect=function($c) use (&$seen) { $seen[$c->id]=time()-60; };
$server->onMessage=function($c,$payload) use (&$devices,&$used,&$seen,&$owners,$public) {
    if ($payload==='ping' && isset($owners[$c->id])) {
        $seen[$c->id]=time();
        $c->send('pong');
        return;
    }
    $grant=authorize($payload,$public);
    if (!$grant || isset($used[$grant['jti']]) || (isset($owners[$c->id]) && $owners[$c->id]!==$grant['sub'])) {
        $c->close();
        return;
    }
    $sub=$grant['sub'];
    $used[$grant['jti']]=$grant['exp'];
    $seen[$c->id]=time();
    $owners[$c->id]=$sub;
    if (isset($devices[$sub]) && $devices[$sub]!==$c) $devices[$sub]->close();
    $devices[$sub]=$c;
    $c->send(json_encode(media($grant)));
    foreach ($grant['wake'] as $peer) {
        if (isset($devices[$peer])) $devices[$peer]->send('sync');
    }
};
$server->onClose=function($c) use (&$devices,&$owners,&$seen) {
    $id=$owners[$c->id]??null;
    if ($id && ($devices[$id]??null)===$c) unset($devices[$id]);
    unset($owners[$c->id],$seen[$c->id]);
};
$server->onWorkerStart=function($worker) use (&$used,&$seen) {
    Timer::add(5,function() use ($worker,&$used,&$seen) {
        foreach ($used as $id=>$until) if ($until<time()) unset($used[$id]);
        foreach ($worker->connections as $c) if (($seen[$c->id]??0)<time()-70) $c->close();
    });
};
Worker::$pidFile='/tmp/worker.pid';
Worker::$logFile='/tmp/worker.log';
Worker::runAll();
