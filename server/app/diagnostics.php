<?php
declare(strict_types=1);

// Technical events from a consenting installation. Files are outside the site's document root.
const GV_DIAG_MAX_EVENTS = 512;
const GV_DIAG_TTL = 604800;
const GV_DIAG_CODES = 'test.enabled app.start app.exit app.crash screen.foreground screen.background screen.open network.state network.changed network.open.failed permission.state permission.prompt permission.result nsd.publish.start nsd.publish.ok nsd.publish.failed nsd.discovery.start nsd.discovery.ok nsd.discovery.stop nsd.discovery.failed nsd.service.found nsd.service.lost nsd.resolve.ok nsd.resolve.failed nsd.resolve.filtered udp.ready udp.join.failed udp.announce.sent udp.announce.failed udp.beacon.valid udp.beacon.rejected tcp.listen tcp.probe tcp.connect.failed tcp.receive.failed tcp.verified peer.online peer.offline peer.count relay.connected relay.failed relay.exchange relay.file.failed join.pending join.approved selection.group selection.person selection.all ptt.press ptt.stop ptt.lock ptt.timeout ptt.received mic.state mic.failed playback.failed message.sent message.received file.transfer snapshot.audio snapshot.known runtime.step';

function gv_diag_location(): string {
    return getenv('GOVORUN_LOG_DIR') ?: dirname(__DIR__,4).'/.govorun/logs';
}
function gv_diag_root(): string {
    $path=gv_diag_location();
    $web=realpath((string)($_SERVER['DOCUMENT_ROOT']??''));
    $absolute=realpath($path);
    if ($absolute===false) {
        if (!is_dir($path) && !@mkdir($path,0700,true) && !is_dir($path)) throw new RuntimeException('storage');
        $absolute=realpath($path);
    }
    if (!$absolute || ($web && ($absolute===$web || str_starts_with($absolute,$web.DIRECTORY_SEPARATOR))))
        throw new RuntimeException('private storage required');
    return $absolute;
}
function gv_diag_lock(string $root,callable $action): mixed {
    $lock=fopen($root.'/.lock','c+b');
    if (!$lock) throw new RuntimeException('lock');
    try {
        if (!flock($lock,LOCK_EX)) throw new RuntimeException('lock');
        return $action();
    } finally {fclose($lock);}
}
function gv_diag_member(PDO $db,string $rid,string $id): void {
    gv_require((bool)gv_query($db,'SELECT 1 FROM govorun_members WHERE rid=? AND device=?',[$rid,$id])->fetchColumn(),403);
}
function gv_diag_path(string $dir,string $id): string {
    return $dir.'/'.hash('sha256',$id).'.json';
}
function gv_diag_load(string $path,int $now): array {
    if (!is_file($path)) return [];
    $data=json_decode(file_get_contents($path),true,16,JSON_THROW_ON_ERROR);
    $data['events']=array_values(array_filter($data['events'],fn(array $e)=>$e['received']>$now-GV_DIAG_TTL));
    return $data['events'] ? $data : [];
}
function gv_diag_events(mixed $items): array {
    gv_require(is_array($items) && array_is_list($items) && count($items)>=1 && count($items)<=48);
    $codes=explode(' ',GV_DIAG_CODES);
    $errors=['','permission','timeout','unreachable','socket','auth','io','state','argument','other','native','anr','memory'];
    foreach ($items as $e) {
        gv_require(is_array($e) && !array_diff(array_keys($e),['id','at','code','value','count','error','trace']));
        if(isset($e['trace'])) gv_require(is_string($e['trace']) && strlen($e['trace'])<=400 &&
            preg_match('/^[A-Za-z0-9_.$:#|<>-]*$/D',$e['trace'])===1);
        gv_require(is_string($e['id']??null) && preg_match('/^[a-zA-Z0-9_-]{8,64}$/D',$e['id'])===1 &&
            is_int($e['at']??null) && $e['at']>=0 && $e['at']<4102444800000 &&
            in_array($e['code']??null,$codes,true) && is_int($e['value']??null) && is_int($e['count']??null) &&
            abs($e['value'])<=2147483648 && abs($e['count'])<=2147483648 && in_array($e['error']??null,$errors,true));
    }
    return $items;
}
function gv_diag_label(mixed $s,int $max): string {
    gv_require(is_string($s) && strlen($s)<=$max && !preg_match('/[[:cntrl:]]/',$s));
    return $s;
}
function gv_diag_store(string $file,array $data): void {
    $json=gv_json($data);
    $tmp=tempnam(dirname($file),'.write-');
    if (!$tmp) throw new RuntimeException('temp');
    try {
        if (file_put_contents($tmp,$json)!==strlen($json) || !rename($tmp,$file)) throw new RuntimeException('write');
    } finally {if(is_file($tmp))unlink($tmp);}
}
function gv_diag_write(PDO $db,string $id,array $body): array {
    gv_require(getenv('GOVORUN_DIAGNOSTICS')!=='off',409);
    $room=$body['room']??null;
    gv_require(is_string($room));
    $rid=$room===''?'unassigned':gv_rid($room);
    if ($room!=='') gv_diag_member($db,$rid,$id);
    $events=gv_diag_events($body['events']??null);
    gv_require(in_array($body['platform']??null,['android','ios'],true));
    $meta=['platform'=>$body['platform'],'version'=>gv_diag_label($body['version']??null,48),
        'system'=>gv_diag_label($body['system']??null,96),'model'=>gv_diag_label($body['model']??null,192)];
    $root=gv_diag_root();
    gv_require(!is_file($root.'/.disabled'),409);
    return gv_diag_lock($root,function() use($db,$id,$rid,$room,$events,$meta,$root) {
        if ($room!=='') gv_diag_member($db,$rid,$id);
        $dir=$root.'/'.$rid;
        if (!is_dir($dir) && !mkdir($dir,0700)) throw new RuntimeException('directory');
        $file=gv_diag_path($dir,$id);
        if ($room==='' && !is_file($file)) gv_require(count(glob($dir.'/*.json')?:[])<512,429);
        $now=time();
        $entries=array_column(gv_diag_load($file,$now)['events']??[],null,'id');
        foreach ($events as $e) $entries[$e['id']]??=$e+['received'=>$now];
        $data=$meta+['last'=>$now,'events'=>array_values(array_slice($entries,-GV_DIAG_MAX_EVENTS,null,true))];
        gv_diag_store($file,$data);
        return ['ack'=>$events[array_key_last($events)]['id']];
    });
}
function gv_diag_read(PDO $db,string $id,array $body): array {
    $rid=gv_rid($body['room']??'');
    gv_require(gv_admin($db,$rid,$id),403);
    $dir=gv_diag_root().'/'.$rid;
    $now=time();
    if (isset($body['device'])) {
        $device=$body['device'];
        gv_require(is_string($device) && gv_id($device));
        gv_diag_member($db,$rid,$device);
        $data=gv_diag_load(gv_diag_path($dir,$device),$now);
        $data['events']=array_reverse($data['events']??[]);
        return $data;
    }
    $devices=[];
    foreach (gv_query($db,'SELECT device FROM govorun_members WHERE rid=?',[$rid])->fetchAll(PDO::FETCH_COLUMN) as $member) {
        $file=gv_diag_path($dir,$member);
        if (!is_file($file) || filemtime($file)<=$now-GV_DIAG_TTL) continue;
        $data=gv_diag_load($file,$now);
        if (!$data) continue;
        unset($data['events']);
        $devices[]=['device'=>$member]+$data;
    }
    usort($devices,fn($a,$b)=>$b['last']<=>$a['last']);
    return ['devices'=>$devices];
}
function gv_diag_remove(string $rid): void {
    gv_require(preg_match('/^[0-9a-f]{64}$/D',$rid)===1);
    if (!is_dir(gv_diag_location())) return;
    $root=gv_diag_root();
    gv_diag_lock($root,function() use($root,$rid){
        $dir=$root.'/'.$rid;
        if (!is_dir($dir)) return;
        foreach (glob($dir.'/*.json')?:[] as $f) unlink($f);
        rmdir($dir);
    });
}
// Called opportunistically by the hosted API, also suitable for the operator's daily cleanup.
function gv_diag_prune(): void {
    $root=gv_diag_root();
    $now=time();
    if (is_file($root.'/.pruned') && filemtime($root.'/.pruned')>$now-3600) return;
    gv_diag_lock($root,function() use($root,$now){
        clearstatcache(true,$root.'/.pruned');
        if (is_file($root.'/.pruned') && filemtime($root.'/.pruned')>$now-3600) return;
        foreach(glob($root.'/*',GLOB_ONLYDIR)?:[] as $dir) {
            foreach(glob($dir.'/*.json')?:[] as $file) {
                if(filemtime($file)<=$now-GV_DIAG_TTL) unlink($file);
                else {
                    $raw=json_decode(file_get_contents($file),true,16,JSON_THROW_ON_ERROR);
                    $keep=array_values(array_filter($raw['events'],fn($e)=>$e['received']>$now-GV_DIAG_TTL));
                    if(count($keep)!==count($raw['events'])) {
                        if(!$keep)unlink($file);
                        else {$raw['events']=$keep;gv_diag_store($file,$raw);}
                    }
                }
            }
            if(count(scandir($dir))===2) rmdir($dir);
        }
        touch($root.'/.pruned');
    });
}
