<?php
declare(strict_types=1);
ini_set('display_errors','0');
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('X-Content-Type-Options: nosniff');
require_once __DIR__.'/protocol.php';
require_once __DIR__.'/diagnostics.php';

function gv_result(array $data): never {
    echo gv_json(['success'=>true,'message'=>'OK','data'=>['service'=>'govorun','version'=>2]+$data]);
    exit;
}

function gv_database(): PDO {
    $dsn=getenv('GOVORUN_DSN');
    if ($dsn) {
        $pdo=new PDO($dsn,getenv('GOVORUN_DB_USER'),getenv('GOVORUN_DB_PASSWORD'));
    } else {
        ob_start();
        require dirname(__DIR__,2).'/system/config.php';
        ob_end_clean();
        $pdo=new PDO("mysql:host=$mysql_server;dbname=$mysql_database;charset=utf8mb4",$mysql_user,$mysql_password);
    }
    $pdo->setAttribute(PDO::ATTR_ERRMODE,PDO::ERRMODE_EXCEPTION);
    $pdo->setAttribute(PDO::ATTR_EMULATE_PREPARES,false);
    return $pdo;
}

function gv_gateway(array &$reply,string $id): void {
    $host=getenv('GOVORUN_WSS') ?: '';
    $pem=getenv('GOVORUN_SIGNING_KEY') ?: '';
    if (!$host && is_file(dirname(__DIR__,4).'/.govorun/endpoint.json')) {
        $dir=dirname(__DIR__,4).'/.govorun/';
        $host=json_decode(file_get_contents($dir.'endpoint.json'),true)['wss']??'';
        $pem=$dir.'signing.pem';
    }
    $scope=$reply['scope'];
    $wake=$reply['wake'];
    unset($reply['scope'],$reply['wake']);
    $reply['hints']=(object)$reply['hints'];
    $reply['gateway']='';
    $reply['ticket']='';
    if (!str_starts_with($host,'wss://') || !is_file($pem)) return;
    $data=gv64(gv_json(['sub'=>hash('sha256',$id),'exp'=>time()+120,'scope'=>$scope,
        'jti'=>gv64(random_bytes(16)),'wake'=>array_slice($wake,0,512)]));
    if (!openssl_sign($data,$signature,file_get_contents($pem),OPENSSL_ALGO_SHA256)) return;
    $reply['gateway']=$host;
    $reply['ticket']=$data.'.'.gv64($signature);
}

try {
    $db=gv_database();
    if ($_SERVER['REQUEST_METHOD']==='GET') {
        $db->query('SELECT rid FROM govorun_rooms LIMIT 0');
        gv_result(['status'=>'ready']);
    }
    gv_require($_SERVER['REQUEST_METHOD']==='POST',405);
    gv_require(strtolower(trim(explode(';',$_SERVER['CONTENT_TYPE']??'')[0]))==='application/json',415);
    $input=file_get_contents('php://input',false,null,0,6000001);
    gv_require(strlen($input)<=6000000,413);
    $body=json_decode($input,true,64,JSON_THROW_ON_ERROR);
    gv_require(is_array($body));
    $method=$body['method']??'';
    $ip=$_SERVER['REMOTE_ADDR']??'';
    if (random_int(1,30)===1) {
        foreach (['govorun_auth','govorun_limits','govorun_queue'] as $table) {
            gv_query($db,"DELETE FROM $table WHERE expires<? LIMIT 400",[time()]);
        }
        gv_query($db,"UPDATE govorun_devices SET lan='' WHERE seen<? AND lan<>'' LIMIT 400",[time()-90]);
    }
    if ($method==='open') {
        gv_limit($db,'open:'.$ip,240);
        gv_result(gv_open($db,$body));
    }
    gv_require(in_array($method,['exchange','sync3','part3','delete3','diagWrite','diagRead'],true),404);
    $authorization=$_SERVER['HTTP_AUTHORIZATION']??$_SERVER['REDIRECT_HTTP_AUTHORIZATION']??'';
    gv_require(str_starts_with($authorization,'Bearer '),401);
    $id=gv_auth($db,substr($authorization,7));
    gv_limit($db,'exchange:'.$id,360);
    gv_limit($db,'net:'.$ip,4800);
    if ($method==='diagWrite' || $method==='diagRead') {
        gv_limit($db,'diagnostics:'.$id,30);
        if (strlen($input)>24000) throw new DomainException('size',413);
        if (random_int(1,20)===1) gv_diag_prune();
        gv_result($method==='diagWrite' ? gv_diag_write($db,$id,$body) : gv_diag_read($db,$id,$body));
    }
    if ($method==='part3') gv_result(gv_part($db,$id,$body));
    $body['archive']=$method==='sync3'?3:0;
    $db->beginTransaction();
    if ($method==='delete3') {
        gv_require(is_string($body['room']??null) && ($body['confirm']??'')===$body['room']);
        gv_delete_project($db,$id,$body['room']);
        gv_diag_remove(gv_rid($body['room']));
        $db->commit();
        gv_result(['deleted'=>true]);
    }
    $reply=gv_exchange($db,$id,$body);
    $db->commit();
    if ($method==='exchange') gv_gateway($reply,$id);
    else unset($reply['wake'],$reply['scope'],$reply['ice'],$reply['hints']);
    gv_result($reply);
} catch (Throwable $e) {
    if (isset($db) && $db->inTransaction()) $db->rollBack();
    $code=$e instanceof DomainException ? $e->getCode() : (($e instanceof JsonException || $e instanceof TypeError)?400:503);
    if ($code===503) error_log('govorun: '.get_class($e).' at '.basename($e->getFile()).':'.$e->getLine());
    http_response_code($code);
    echo gv_json(['success'=>false,'message'=>match ($code) {
        401=>'Требуется авторизация устройства',403=>'Нет доступа',429=>'Повторите запрос позже',
        503=>'Сервис временно недоступен',default=>'Проверьте запрос'
    },'errors'=>['code'=>$code]]);
}
