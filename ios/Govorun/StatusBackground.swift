import BackgroundTasks
import UIKit

final class StatusBackground:NSObject,UIApplicationDelegate {
    static let identifier="ru.govorun.intercom.status"
    static var refresh:(@MainActor () async -> Bool)?
    nonisolated static func schedule(){
        Task { @MainActor in
            guard UIApplication.shared.backgroundRefreshStatus == .available else{return}
            let request=BGAppRefreshTaskRequest(identifier:identifier)
            request.earliestBeginDate=Date().addingTimeInterval(15*60)
            try? BGTaskScheduler.shared.submit(request)
        }
    }
    func application(_ application:UIApplication,didFinishLaunchingWithOptions options:[UIApplication.LaunchOptionsKey:Any]?=nil)->Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier:Self.identifier,using:.main){task in
            var finished=false
            func finish(_ ok:Bool){
                guard !finished else{return}
                finished=true;task.setTaskCompleted(success:ok)
            }
            let work=Task { @MainActor in
                let ok=await StatusBackground.refresh?() ?? false
                finish(ok && !Task.isCancelled)
            }
            task.expirationHandler={DispatchQueue.main.async {work.cancel();finish(false)}}
        }
        return true
    }
}
