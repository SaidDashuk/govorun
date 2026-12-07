<?php
declare(strict_types=1);
require __DIR__ . '/../app/protocol.php';

function check(bool $ok): void {
    if (!$ok) { throw new RuntimeException('check failed at '.debug_backtrace()[0]['line']); }
}
function phone(): array {
    $key = openssl_pkey_new(['private_key_type'=>OPENSSL_KEYTYPE_EC,'curve_name'=>'prime256v1']);
    $p = openssl_pkey_get_details($key)['ec'];
    $id = gv64("\x04".str_pad($p['x'],32,"\0",STR_PAD_LEFT).str_pad($p['y'],32,"\0",STR_PAD_LEFT));
    return [$key, $id.'.'.$id];
}
function sign_body($key, string $data): string {
    openssl_sign($data,$sig,$key,OPENSSL_ALGO_SHA256);
    return gv64($sig);
}
function login(PDO $db, $key, string $id): string {
    $q = gv_open($db,['id'=>$id]);
    $payload = ['id'=>$id,'nonce'=>$q['nonce'],'proof'=>sign_body($key,'govorun/2:'.$q['nonce'])];
    $session = gv_open($db,$payload);
    try { gv_open($db,$payload); check(false); } catch (DomainException $e) { check($e->getCode()===401); }
    return $session['token'];
}
$db = new PDO('sqlite::memory:');
$db->exec(preg_replace('/ ENGINE=InnoDB[^;]*/','',file_get_contents(__DIR__.'/../sql/2026-12-07_govorun.sql')));
$db->exec(file_get_contents(__DIR__.'/../sql/2026-12-07_queue_order.sql'));
$db->exec(preg_replace(['/ ENGINE=InnoDB[^;]*/', '/, KEY [a-z]+\\([a-z,]+\\)/'],'',file_get_contents(__DIR__.'/../sql/2026-12-07_archive.sql')));
[$key,$a]=phone(); [$bkey,$b]=phone(); [, $c]=phone();
$token=login($db,$key,$a);
check(gv_auth($db,$token)===$a);
login($db,$bkey,$b);
$room=gv64(random_bytes(16)).'~'.$a;
$create=['room'=>$room,'seq'=>0,'key'=>'abc','actor'=>$a,'op'=>'create','target'=>'empty','value'=>'Камера','name'=>'Оля'];
$create['sig']=sign_body($key,gv_json($create));
$base=['rooms'=>[$room],'active'=>$room,'books'=>[$room=>[$create]],'rejected'=>[]];
$call=fn($who,$state,$lan='192.168.1.4:9800',$out=[])=>gv_exchange($db,$who,['state'=>$state,'lan'=>$lan,'send'=>$out]);
$call($a,$base);
$wait=['rooms'=>[],'waiting'=>['room'=>$room,'ticket'=>'test-11','name'=>'Антон','admins'=>[$a]]];
$guest=$call($b,$wait);
check($guest['stored']==='test-11');
check(!$guest['hints'] && !$guest['online']);
check(count($call($a,$base)['requests'])===1);
$call($b,$wait);
check(count($call($a,$base)['requests'])===1);
$add=['room'=>$room,'seq'=>1,'key'=>'def','actor'=>$a,'op'=>'add','target'=>$b,'value'=>'','name'=>'Антон'];
$add['sig']=sign_body($key,gv_json($add));
$base['books'][$room][]=$add;
$call($a,$base,'192.168.1.8:9822');
check(count((array)$call($b,$wait)['books'])===1);
$member=['rooms'=>[$room],'active'=>$room];
check($call($b,$member)['hints'][$a]==='192.168.1.8:9822');
$frame=['id'=>'unique','to'=>$b,'room'=>$room,'body'=>'encrypted'];
check($call($c,$member,'',[$frame])['accepted']===[]);
check(!$call($c,$member)['online']);
check($call($a,$base,'',[$frame])['accepted']===['unique']);
$call($a,$base,'',[$frame]);
check(count($call($b,$member)['receive'])===1);
$archive=['id'=>'message-001','to'=>$b,'room'=>$room,'body'=>'opaque-ciphertext'];
$sync=fn($who,$state,$send=[],$ack=[])=>gv_exchange($db,$who,['archive'=>3,'state'=>$state,'send'=>$send,'ack'=>$ack]);
check($sync($a,$base,[$archive])['accepted']===['message-001']);
$sync($a,$base,[$archive]);
$db->exec("UPDATE govorun_queue SET expires=0");
$inbox=$sync($b,$member);
check(count($inbox['receive'])===1 && $inbox['receive'][0]['body']==='opaque-ciphertext');
check($sync($b,$member,[],['message-001'])['receive']===[]);
check($sync($c,$member)['receive']===[]);
check((int)$db->query("SELECT COUNT(*) FROM govorun_archive")->fetchColumn()===1);
$part=['room'=>$room,'sender'=>$a,'file'=>'blob-1','part'=>0,'total'=>1,'body'=>'encrypted_file'];
check(gv_part($db,$a,$part)['stored']===0);
try {gv_part($db,$b,array_diff_key($part,['body'=>1]));check(false);} catch(DomainException $e){check($e->getCode()===403);}
$sync($a,$base,[['id'=>'f1','room'=>$room,'to'=>$b,'file'=>'blob-1','body'=>'note']]);
check(gv_part($db,$b,array_diff_key($part,['body'=>1]))['body']==='encrypted_file');
try {gv_part($db,$c,array_diff_key($part,['body'=>1]));check(false);} catch(DomainException $e){check($e->getCode()===403);}
$bad=$base;
$bad['books'][$room][1]['target']=$c;
try { $call($a,$bad);check(false); } catch(DomainException $e){ check($e->getCode()===403); }
check(!$call($c,$member)['online']);
$db->exec("UPDATE govorun_devices SET seen=0");
check(!$call($b,$member)['hints']);
check(gv_lan('127.0.0.1:22')==='' && gv_lan('192.168.0.1:99999')==='');
$pref=$sync($a,$base+['theme'=>'light','themeAt'=>100]);
check($pref['theme']==='light' && $pref['themeAt']===100);
check($sync($a,$base+['theme'=>'dark','themeAt'=>50])['theme']==='light');
check($sync($b,$member)['theme']==='');
try {gv_delete_project($db,$b,$room);check(false);} catch(DomainException $e){check($e->getCode()===403);}
gv_delete_project($db,$a,$room);
$sync($a,$base);
foreach(['archive','parts','rooms','members','requests','queue'] as $table)
    check((int)$db->query("SELECT COUNT(*) FROM govorun_".$table)->fetchColumn()===0);
echo "OK - proof, replay, approval, two projects' access boundaries, changing IP, expiry and deduplication\n";
